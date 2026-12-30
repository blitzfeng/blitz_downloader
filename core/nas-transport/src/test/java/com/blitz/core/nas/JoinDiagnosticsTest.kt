package com.blitz.core.nas

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test

class JoinDiagnosticsTest {
    private val diagnostic = JoinDiagnostics(NetworkState(1, true, false), false)
    private val gson = Gson()

    @Test fun onlyShowsKnownCategoriesAndDoesNotRecountEvents() {
        fun failure(raw: String) = gson.toJson(mapOf("event" to mapOf(
            "ConnectError" to listOf("udp://192.0.2.4:11010", "V4", raw))))
        val node = mapOf(
            "myNodeInfo" to mapOf("stunInfo" to mapOf("udpNatType" to "Restricted")),
            "events" to listOf("bad json", failure("handshake timeout after 2s sensitive"),
                failure("connect timeout after 1s"))
        )
        val json = gson.toJson(mapOf("map" to mapOf("test" to node)))
        repeat(3) { diagnostic.observe(json, false) }
        val result = diagnostic.summary()
        assertTrue(result.contains("UDP NAT 已识别"))
        assertTrue(result.contains("2 条 · 握手失败或超时"))
        assertFalse(result.contains("192.0.2.4"))
        assertFalse(result.contains("sensitive"))
    }

    @Test fun tracksInstanceErrorsAndLostPeers() {
        diagnostic.observe("""{"map":{"a":{"my_node_info":{"stun_info":{"udp_nat_type":0}}}}}""", true)
        diagnostic.observe("""{"map":{"a":{"error_msg":"sensitive permission denied"}}}""", false)
        diagnostic.observe("malformed", false)
        val result = diagnostic.summary()
        assertTrue(result.contains("曾连上节点"))
        assertTrue(result.contains("UDP NAT 未识别"))
        assertTrue(result.contains("系统拒绝操作"))
        assertFalse(result.contains("最近连接错误"))
        assertFalse(diagnostic.retryWithoutListener)
        assertFalse(result.contains("sensitive"))
    }

    @Test fun onlyDeniedUdpListenerCanRetryOnce() {
        fun snapshot(error: String) = gson.toJson(mapOf("map" to mapOf("test" to mapOf("errorMsg" to error))))
        val udp = "required listener failed to start: failed to listen on udp://0.0.0.0:0"
        val denied = snapshot("$udp: Permission denied (os error 13)")
        diagnostic.observe(denied, false)
        assertTrue(diagnostic.retryWithoutListener)
        assertTrue(diagnostic.summary().contains("本机 UDP 监听"))
        assertTrue(diagnostic.summary().contains("EACCES"))
        assertFalse(diagnostic.summary().contains("0.0.0.0"))
        assertFalse(diagnostic.summary().contains("最近连接错误"))
        val retry = JoinDiagnostics(NetworkState(2, false, false, 2), false, compatibility = true)
        retry.observe(denied, false)
        assertFalse(retry.retryWithoutListener)
        assertTrue(retry.summary().contains("兼容模式"))
        for (message in listOf("Operation not permitted (os error 1)", "$udp: Address already in use (os error 98)",
            "failed to listen on tcp://sensitive: Permission denied")) {
            val other = JoinDiagnostics(NetworkState(1, true, false), false)
            other.observe(snapshot(message), false)
            assertNotNull(other.startupFailure)
            assertFalse(other.retryWithoutListener)
            assertFalse(other.summary().contains("sensitive"))
        }
    }

    @Test fun peerErrorDoesNotTerminateStartup() {
        val event = gson.toJson(mapOf("event" to mapOf("ConnectError" to
            listOf("udp://192.0.2.4:11010", "V4", "Permission denied (os error 13)"))))
        diagnostic.observe(gson.toJson(mapOf("map" to mapOf("test" to mapOf("events" to listOf(event))))), false)
        assertNull(diagnostic.startupFailure)
        assertFalse(diagnostic.retryWithoutListener)
        assertTrue(diagnostic.summary().contains("1 条"))
    }

    @Test fun compatibilityOnlyDropsExplicitListener() {
        val profile = EasyTierProfile.parse("""
            network_name = "test"
            network_secret = "test-only-not-for-production"
            ipv4 = "10.5.6.11/24"
            uri = "udp://192.0.2.4:11010"
        """.trimIndent())
        val normal = profile.config(12345, compact = true, node = NasNode.WATCH, address = 12)
        val retry = profile.config(12345, compact = true, node = NasNode.WATCH, address = 12, listenUdp = false)
        assertTrue(retry.contains("listeners = []"))
        assertEquals(normal.replace("""["udp://0.0.0.0:0"]""", "[]"), retry)
    }
}
