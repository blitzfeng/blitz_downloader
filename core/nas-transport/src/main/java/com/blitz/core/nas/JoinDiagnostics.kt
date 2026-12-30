package com.blitz.core.nas

import com.google.gson.JsonObject
import com.google.gson.JsonParser

// EasyTier 的事件包含地址和异常详情。仅从中提取固定类别，不缓存或显示原文。
internal class JoinDiagnostics(
    private val network: NetworkState, private val bound: Boolean, val compatibility: Boolean = false,
) {
    var startupFailure: String? = null
        private set
    var retryWithoutListener = false
        private set
    var socketCheck: String? = null
    private var nat = false
    private var state = "等待实例"
    private var lastFailure: String? = null
    private var errorCount = 0
    private var hadPeer = false

    fun observe(json: String, joined: Boolean) {
        hadPeer = hadPeer || joined
        try {
            val map = JsonParser.parseString(json).asJsonObject.getAsJsonObject("map")
            val node = map?.entrySet()?.singleOrNull()?.value?.asJsonObject ?: return
            val error = (node.get("errorMsg") ?: node.get("error_msg"))?.takeIf { it.isJsonPrimitive }?.asString
            val me = node.get("myNodeInfo") ?: node.get("my_node_info")
            if (!error.isNullOrBlank()) {
                // 2.7.2 的 latest_error 只在启动失败并开始关闭时写入。尚未就绪时没有事件列表。
                val message = error.lowercase()
                val udp = "failed to listen on udp://" in message
                val phase = when {
                    udp -> "本机 UDP 监听"
                    "required listener failed" in message -> "本机监听"
                    "port forward" in message || "port_forward" in message -> "本机端口转发"
                    "packet proxy" in message -> "本机数据包代理"
                    else -> "本机实例初始化"
                }
                val code = when {
                    "os error 13)" in message -> " · EACCES"
                    "os error 1)" in message -> " · EPERM"
                    "os error 98)" in message -> " · EADDRINUSE"
                    else -> ""
                }
                startupFailure = "$phase · ${classify(message)}$code"
                retryWithoutListener = udp && denied(message) && !compatibility && !hadPeer
                return
            }
            if (me?.isJsonObject == true) {
                state = "实例就绪"
                val info = me.asJsonObject
                val stun = info.get("stunInfo") ?: info.get("stun_info")
                if (stun?.isJsonObject == true) {
                    val type = stun.asJsonObject.get("udpNatType") ?: stun.asJsonObject.get("udp_nat_type")
                    if (type?.isJsonPrimitive == true &&
                        type.asString.uppercase() !in setOf("", "UNKNOWN", "0", "NAT_TYPE_UNKNOWN")) nat = true
                }
            }
            // 原生事件是最新在前的滚动列表。每次轮询不能重复累加。
            val events = node.getAsJsonArray("events") ?: return
            val failures = events.mapNotNull { entry ->
                runCatching {
                    val event = JsonParser.parseString(entry.asString).asJsonObject.getAsJsonObject("event")
                    connectFailure(event)
                }.getOrNull()
            }
            errorCount = failures.size
            failures.firstOrNull()?.let { lastFailure = it }
        } catch (_: RuntimeException) {
            // 诊断字段缺失或类型变化不能影响组网。
        }
    }

    private fun connectFailure(event: JsonObject): String? {
        val fields = event.getAsJsonArray("ConnectError") ?: return null
        if (fields.size() != 3 || !fields[0].asString.startsWith("udp://")) return null
        return classify(fields[2].asString)
    }

    private fun denied(text: String) = "permission denied" in text || "operation not permitted" in text ||
        "os error 13)" in text || "os error 1)" in text

    private fun classify(raw: String): String {
        val text = raw.lowercase()
        return when {
            denied(text) -> "系统拒绝操作"
            "address already in use" in text || "os error 98)" in text -> "端口已占用"
            "network is unreachable" in text || "host unreachable" in text ||
                "no route to host" in text -> "没有可用路由"
            "connection refused" in text -> "连接被拒绝"
            "secret mismatch" in text || "secret does not match" in text ||
                "secretkeyerror" in text || "network mismatch" in text -> "组网身份不匹配"
            "handshake" in text -> "握手失败或超时"
            "address family" in text || "cannot assign requested address" in text -> "地址不可用"
            "resolve" in text || "dns" in text -> "地址解析失败"
            "timeout" in text || "timed out" in text -> "连接超时"
            else -> "其他连接错误"
        }
    }

    fun summary(): String {
        val link = when {
            network.wifi -> "Wi-Fi"
            network.mobileId != 0L -> "移动网络"
            else -> "其他网络"
        }
        val route = if (bound) "指定移动网络" else "系统选网"
        val mode = if (compatibility) " · 兼容模式" else ""
        val udp = if (nat) "已识别" else "未识别"
        val peer = if (hadPeer) " · 曾连上节点" else ""
        startupFailure?.let {
            val prior = if (hadPeer) "$peer · UDP NAT $udp" else ""
            return "$link · $route$mode$prior\n$it" + (socketCheck?.let { check -> "\n$check" } ?: "")
        }
        val failure = lastFailure ?: "暂无错误事件"
        return "$link · $route$mode · $state · UDP NAT $udp$peer\n最近连接错误 $errorCount 条 · $failure"
    }
}
