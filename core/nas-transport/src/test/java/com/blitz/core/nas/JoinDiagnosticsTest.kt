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
        assertTrue(result.contains("系统拒绝访问网络"))
        assertFalse(result.contains("sensitive"))
    }
}
