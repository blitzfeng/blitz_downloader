package com.blitz.core.nas

import android.os.Build
import android.os.SystemClock
import com.easytier.jni.EasyTierJNI as Native
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Socket

class NasStartupTest {
    @Test fun forwardOverIpv4() = pair(false)
    @Test fun forwardOverIpv6() = pair(true)

    // 仅使用模拟节点、回环地址和合成字节，实际执行随包 JNI 的 TCP 转发及 QUIC。
    private fun pair(ipv6: Boolean) {
        assumeTrue(BuildConfig.EASYTIER_PACKAGED && "arm64-v8a" in Build.SUPPORTED_ABIS)
        val endpoint = if (ipv6) "[::1]" else "127.0.0.1"
        val port = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        val profile = EasyTierProfile.parse("""
            network_name = "local-pair"
            network_secret = "test-only-not-for-production"
            ipv4 = "10.5.6.12/24"
            uri = "udp://127.0.0.1:11010"
        """.trimIndent())
        val client = profile.config(port, node = NasNode.WATCH, address = 12)
            .replace("udp://127.0.0.1:11010", "udp://$endpoint:11010")
        val server = """
            instance_name = "test-nas"
            ipv4 = "10.5.6.1/24"
            dhcp = false
            listeners = ["udp://$endpoint:11010"]
            [network_identity]
            network_name = "local-pair"
            network_secret = "test-only-not-for-production"
            [[proxy_network]]
            cidr = "127.0.0.1/32"
            mapped_cidr = "10.5.7.1/32"
            [flags]
            private_mode = true
            enable_ipv6 = $ipv6
            no_tun = true
            bind_device = false
            use_smoltcp = true
            disable_upnp = true
            disable_relay_data = true
        """.trimIndent()
        Native.selectNetwork(0)
        try {
            assertEquals(0, Native.runNetworkInstance(server))
            assertEquals(0, Native.runNetworkInstance(client))
            val family = if (ipv6) "IPv6" else "IPv4"
            val deadline = SystemClock.elapsedRealtime() + 15000
            while (homeConnections(Native.collectNetworkInfos(4) ?: "{}", profile.target)
                    .none { connectionFamily(it) == family }) {
                assertTrue("$family 未建立直连", SystemClock.elapsedRealtime() < deadline)
                SystemClock.sleep(250)
            }
            ServerSocket(5245, 1, LOOPBACK).use { receiver ->
                receiver.soTimeout = 10000
                Socket(LOOPBACK, port).use { sender ->
                    sender.soTimeout = 5000
                    sender.getOutputStream().write(87)
                    receiver.accept().use { peer ->
                        peer.soTimeout = 5000
                        assertEquals(87, peer.getInputStream().read())
                        peer.getOutputStream().write(93)
                        assertEquals(93, sender.getInputStream().read())
                        assertTrue(quic(Native.callJsonRpc("api.instance.TcpProxyRpcService",
                            "ListTcpProxyEntry", "quic_src",
                            """{"instance":{"instanceSelector":{"name":"blitz-watch"}}}""") ?: "{}"))
                    }
                }
            }
        } finally {
            runCatching { Native.deleteNetworkInstance(NasNode.WATCH.instance) }
            runCatching { Native.deleteNetworkInstance("test-nas") }
            Native.selectNetwork(0)
        }
    }

    @Test fun occupiedListenerFailsThenSameInstanceStartsWithoutListener() {
        assumeTrue(BuildConfig.EASYTIER_PACKAGED && "arm64-v8a" in Build.SUPPORTED_ABIS)
        assertEquals("本机自检 · UDP 正常 · 回环 TCP 正常", localBindReport())
        val profile = EasyTierProfile.parse("""
            network_name = "test"
            network_secret = "test-only-not-for-production"
            ipv4 = "10.5.6.11/24"
            uri = "udp://127.0.0.1:11010"
        """.trimIndent())
        val node = NasNode.WATCH
        val port = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        DatagramSocket(0, LOOPBACK).use { occupied ->
            for (listen in listOf(true, false)) {
                val config = profile.config(port, node = node, address = 12, listenUdp = listen)
                    .replace("udp://0.0.0.0:0", "udp://127.0.0.1:${occupied.localPort}")
                    .replace("[network_identity]", """
                        stun_servers = ["127.0.0.1:3478"]
                        tcp_stun_servers = ["127.0.0.1:3478"]
                        stun_servers_v6 = ["[::1]:3478"]
                        [network_identity]
                    """.trimIndent())
                val diagnostic = JoinDiagnostics(NetworkState(1, true, false), false, !listen)
                Native.selectNetwork(0)
                assertEquals(0, Native.runNetworkInstance(config))
                try {
                    val deadline = SystemClock.elapsedRealtime() + 8000
                    var ready = false
                    while (SystemClock.elapsedRealtime() < deadline) {
                        val json = Native.collectNetworkInfos(4) ?: "{}"
                        diagnostic.observe(json, false)
                        val info = JsonParser.parseString(json).asJsonObject.getAsJsonObject("map")
                            ?.getAsJsonObject(node.instance)
                        ready = info?.has("myNodeInfo") == true || info?.has("my_node_info") == true
                        if (diagnostic.startupFailure != null || ready) break
                        SystemClock.sleep(100)
                    }
                    if (listen) {
                        assertTrue(diagnostic.summary(), diagnostic.startupFailure?.contains("本机 UDP 监听") == true)
                        assertFalse(diagnostic.retryWithoutListener)
                    } else {
                        assertNull(diagnostic.startupFailure)
                        assertTrue(diagnostic.summary(), ready)
                    }
                } finally {
                    assertEquals(0, Native.deleteNetworkInstance(node.instance))
                }
            }
        }
    }
}
