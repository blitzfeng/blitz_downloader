package com.blitz.core.nas

import android.os.Build
import android.os.SystemClock
import com.easytier.jni.EasyTierJNI as Native
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket

/** 仅在测试包的进程内建立隔离管理节点。生成的临时凭据不离开本进程。 */
class DeviceCredentialTest {
    @Test fun independentJoinAndRevoke() = checkForwardAndRevoke(5245)

    @Test fun personalGatewayJoinAndRevoke() = checkForwardAndRevoke(5246)

    private fun checkForwardAndRevoke(destination: Int) {
        assumeTrue(BuildConfig.EASYTIER_PACKAGED && "arm64-v8a" in Build.SUPPORTED_ABIS)
        val server = """
            instance_name = "device-test"
            ipv4 = "10.5.6.1/24"
            dhcp = false
            listeners = ["udp://127.0.0.1:11010"]
            stun_servers = ["127.0.0.1:9"]
            tcp_stun_servers = ["127.0.0.1:9"]
            [network_identity]
            network_name = "loopback"
            network_secret = "${nonce()}"
            [secure_mode]
            enabled = true
            [[proxy_network]]
            cidr = "127.0.0.1/32"
            mapped_cidr = "10.5.7.1/32"
            [flags]
            private_mode = true
            enable_ipv6 = false
            no_tun = true
            bind_device = false
            use_smoltcp = true
            disable_upnp = true
            disable_relay_data = true
        """.trimIndent()
        fun rpc(method: String, data: JSONObject) = JSONObject(checkNotNull(Native.callJsonRpc(
            "api.instance.CredentialManageRpcService", method, "",
            data.put("instance", JSONObject("""{"instanceSelector":{"name":"device-test"}}""")).toString())))
        fun connected() = homeConnections(Native.collectNetworkInfos(4) ?: "{}", "10.5.7.1").isNotEmpty()
        fun expect(wanted: Boolean) {
            val end = SystemClock.elapsedRealtime() + 18000
            while (connected() != wanted) {
                assertTrue("未达到预期的独立凭据连接状态", SystemClock.elapsedRealtime() < end)
                SystemClock.sleep(250)
            }
        }
        Native.selectNetwork(0)
        try {
            assertEquals(0, Native.runNetworkInstance(server))
            SystemClock.sleep(500)
            val issued = rpc("GenerateCredential", JSONObject().put("ttlSeconds", 600).put("reusable", false))
            val secret = issued.optString("credentialSecret", issued.optString("credential_secret"))
            val id = issued.optString("credentialId", issued.optString("credential_id"))
            require(id.isNotEmpty() && secret.isNotEmpty())
            val profile = EasyTierProfile.device("loopback", secret, "udp://127.0.0.1:11010", "10.5.6", port = destination)
            val port = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
            val config = profile.config(port, false, false, NasNode.WATCH, 12)
                .replace("dhcp = false", "dhcp = false\nstun_servers = [\"127.0.0.1:9\"]\ntcp_stun_servers = [\"127.0.0.1:9\"]")
            assertFalse(config.contains("network_secret"))
            assertEquals(0, Native.runNetworkInstance(config))
            expect(true)
            ServerSocket(destination, 1, LOOPBACK).use { receiver ->
                receiver.soTimeout = 10000
                Socket(LOOPBACK, port).use { client ->
                    client.soTimeout = 5000
                    client.getOutputStream().write(7)
                    receiver.accept().use { peer ->
                        peer.soTimeout = 5000
                        assertEquals(7, peer.getInputStream().read())
                        peer.getOutputStream().write(8)
                        assertEquals(8, client.getInputStream().read())
                    }
                }
            }
            assertTrue(rpc("RevokeCredential", JSONObject().put("credentialId", id)).getBoolean("success"))
            expect(false)
            assertEquals(0, Native.deleteNetworkInstance(NasNode.WATCH.instance))
            assertEquals(0, Native.runNetworkInstance(config))
            repeat(20) {
                SystemClock.sleep(250)
                assertFalse(connected())
            }
        } finally {
            runCatching { Native.deleteNetworkInstance(NasNode.WATCH.instance) }
            runCatching { Native.deleteNetworkInstance("device-test") }
            Native.selectNetwork(0)
        }
    }
}
