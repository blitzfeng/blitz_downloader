package com.blitz.downloader.probe

import android.os.SystemClock
import com.easytier.jni.EasyTierJNI as Native
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.*

internal class ProbeFailure(val hint: String) : Exception()

internal typealias Profile = com.blitz.core.nas.EasyTierProfile
internal fun direct(json: String, target: String) = com.blitz.core.nas.homeConnections(json, target).isNotEmpty()
internal fun quic(json: String) = com.blitz.core.nas.quic(json)
internal fun hasPeer(json: String) = com.blitz.core.nas.hasPeer(json)
internal fun homeConnections(json: String, target: String) = com.blitz.core.nas.homeConnections(json, target)
internal fun JsonObject.items(key: String) = getAsJsonArray(key)?.map { it.asJsonObject }.orEmpty()

internal class JoinProgress(private val target: String) {
    private var peer: Long? = null
    private var route: Long? = null
    private var nat: Long? = null

    fun observe(json: String, ms: Long) {
        if (peer == null && hasPeer(json)) peer = ms
        val nodes = JsonParser.parseString(json).asJsonObject.getAsJsonObject("map") ?: return
        for ((_, value) in nodes.entrySet()) {
            val node = value.asJsonObject
            val me = node.getAsJsonObject("myNodeInfo") ?: node.getAsJsonObject("my_node_info")
            val stun = me?.getAsJsonObject("stunInfo") ?: me?.getAsJsonObject("stun_info")
            val type = (stun?.get("udpNatType") ?: stun?.get("udp_nat_type"))?.asString
            if (nat == null && type != null && type.uppercase() !in setOf("UNKNOWN","0","NAT_TYPE_UNKNOWN")) nat = ms
            if (route == null && node.items("routes").any { r ->
                val targets = r.getAsJsonArray("proxyCidrs") ?: r.getAsJsonArray("proxy_cidrs")
                targets?.any { it.asString == target || it.asString == "$target/32" } == true
            }) route = ms
        }
    }

    private fun stamp(ms: Long?) = ms?.let { "$it ms" } ?: "未观测"
    fun summary() = "首个节点 ${stamp(peer)} · UDP NAT ${stamp(nat)} · 家庭路由 ${stamp(route)}"
}

internal class Tunnel(private val profile: Profile, private val compact: Boolean = false,
                      private val dualStack: Boolean = true, private val onPath: (String) -> Unit = {}) {
    private val paths = PathStats()
    val port = ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { it.localPort }
    fun connected(snapshot: String = Native.collectNetworkInfos(4) ?: "{}"): Boolean {
        val conns = homeConnections(snapshot,profile.target)
        if (conns.isEmpty()) return false
        onPath(paths.observe(conns))
        return true
    }
    fun quicActive() = quic(Native.callJsonRpc("api.instance.TcpProxyRpcService",
        "ListTcpProxyEntry","quic_src","""{"instance":{"instanceSelector":{"name":"blitz-probe"}}}""") ?: "{}")

    suspend fun run(handle: Long, report: (String) -> Unit, stages: (String) -> Unit, block: suspend () -> Unit) {
        val start = SystemClock.elapsedRealtime()
        val progress = JoinProgress(profile.target)
        Native.selectNetwork(handle)
        var started = false
        try {
            check(Native.runNetworkInstance(profile.config(port,compact,dualStack)) == 0)
            started = true
            var joined = false
            val budget = 210000L
            while (SystemClock.elapsedRealtime() - start < budget) {
                currentCoroutineContext().ensureActive()
                val count = Native.boundSockets()
                if (handle != 0L && count < 0) throw ProbeFailure("系统拒绝选网（错误码 "+(-count)+"），请取消勾选指定移动网络")
                val snapshot = Native.collectNetworkInfos(4) ?: "{}"
                val elapsed = SystemClock.elapsedRealtime() - start
                progress.observe(snapshot,elapsed)
                stages(progress.summary())
                if (elapsed >= budget) break
                joined = hasPeer(snapshot)
                if (connected(snapshot) && (handle == 0L || count > 0)) {
                    currentCoroutineContext().ensureActive()
                    report("家庭 P2P 已建立，正在检查 QUIC")
                    block()
                    return
                }
                val stage = if (joined) "已连组网节点，等待家庭 P2P" else "等待协调节点"
                report("$stage · ${elapsed/1000} / 210 秒")
                delay(minOf(1000L,budget-elapsed))
            }
            throw ProbeFailure(if (joined) "组网节点在线，家庭 P2P 未建立，请检查 UDP 分流"
                else "协调节点未连通，请核对组网配置和 UDP 11010 分流")
        } finally {
            try {
                if (started) check(Native.deleteNetworkInstance("blitz-probe") == 0)
            } finally { Native.selectNetwork(0) }
        }
    }
}
