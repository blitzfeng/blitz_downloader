package com.blitz.core.nas

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.*
import android.net.NetworkRequest
import android.net.LinkProperties
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.easytier.jni.EasyTierJNI as Native
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import okhttp3.*
import java.io.IOException
import java.net.InetSocketAddress
import java.net.InetAddress
import java.net.Inet4Address
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// 只使用实际 Wi-Fi 的唯一私有 IPv4 默认网关，不把 VPN 路由或 DNS 当成候选。
internal fun privateGateway(candidates: List<InetAddress>): InetAddress? =
    candidates.filterIsInstance<Inet4Address>().distinct().singleOrNull()?.takeIf { it.isSiteLocalAddress }

internal class AndroidNetworks(context: Context) : Networks {
    private val cm = requireNotNull(context.getSystemService(ConnectivityManager::class.java))

    @Suppress("DEPRECATION")
    override fun current(): NetworkState {
        val active = cm.activeNetwork ?: return NetworkState(0, false, false)
        val caps = cm.getNetworkCapabilities(active) ?: return NetworkState(0, false, false)
        val vpn = caps.hasTransport(TRANSPORT_VPN)
        fun physical(type: Int) = cm.allNetworks.singleOrNull { network ->
            cm.getNetworkCapabilities(network)?.let {
                it.hasTransport(type) && it.hasCapability(NET_CAPABILITY_NOT_VPN) &&
                    it.hasCapability(NET_CAPABILITY_INTERNET)
            } == true
        }
        val wifi = caps.hasTransport(TRANSPORT_WIFI) && !caps.hasTransport(TRANSPORT_CELLULAR)
        val wifiNetwork = if (vpn && wifi) physical(TRANSPORT_WIFI) else active.takeIf { wifi }
        val gateway = wifiNetwork?.let(cm::getLinkProperties)?.routes?.let { routes ->
            privateGateway(routes.filter { it.isDefaultRoute }.mapNotNull { it.gateway })
        }
        // VPN 无法报告实际承载，或存在 Wi-Fi 和蜂窝混合承载时，暂停仅 Wi-Fi 任务。
        return NetworkState(active.networkHandle, wifiNetwork != null, vpn,
            if (vpn && !wifi) physical(TRANSPORT_CELLULAR)?.networkHandle ?: 0L
            else if (!vpn && caps.hasTransport(TRANSPORT_CELLULAR)) active.networkHandle else 0L,
            wifiNetwork?.networkHandle ?: 0L, gateway)
    }

    override fun observe(change: () -> Unit) {
        fun callback() = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = change()
            override fun onLinkPropertiesChanged(network: Network, links: LinkProperties) = change()
            override fun onLost(network: Network) = change()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = change()
        }
        cm.registerDefaultNetworkCallback(callback())
        cm.registerNetworkCallback(NetworkRequest.Builder().addCapability(NET_CAPABILITY_INTERNET).build(), callback())
    }
}

internal suspend fun probe(
    site: HttpUrl, target: InetSocketAddress, timeoutMs: Long,
    builder: OkHttpClient.Builder = OkHttpClient.Builder(), verify: () -> Unit = {},
) {
    val client = builder.forHome(site, null, target) {}
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
    val call = client.newCall(Request.Builder().url(requireNotNull(site.resolve(PUBLIC_PATH))).build())
    try {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(NasFailure(if (e is SSLException) NasError.CERTIFICATE else NasError.PROBE))
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            require(it.code == 200)
                            val source = requireNotNull(it.body).source()
                            require(!source.request(256L * 1024 + 1))
                            val json = JsonParser.parseString(source.readUtf8()).asJsonObject
                            val code = json.getAsJsonPrimitive("code")
                            require(code.isNumber && code.asString == "200" && json.get("data")?.isJsonObject == true)
                            verify()
                        }
                        continuation.resume(Unit)
                    } catch (e: Exception) {
                        continuation.resumeWithException(e as? NasFailure ?: NasFailure(NasError.PROBE))
                    }
                }
            })
        }
    } finally {
        client.connectionPool.evictAll()
    }
}

private inline fun <T> nativeCall(action: () -> T): T = try {
    action()
} catch (failure: NasFailure) {
    throw failure
} catch (_: LinkageError) {
    throw NasFailure(NasError.NATIVE)
} catch (_: Exception) {
    // JNI 的异常可能包含 TOML 和远端信息，不传播原始消息或原因链。
    throw NasFailure(NasError.TUNNEL)
}

// 仅在启动失败后测试本机临时端口。无需 DNS、远端地址或组网凭据，不发送数据包。
internal fun localBindReport(): String {
    fun check(type: Int, address: InetAddress): String {
        var step = "创建"
        return try {
            val fd = Os.socket(OsConstants.AF_INET, type, 0)
            try {
                step = "绑定"
                Os.bind(fd, address, 0)
                if (type == OsConstants.SOCK_STREAM) {
                    step = "监听"
                    Os.listen(fd, 1)
                }
                "正常"
            } finally { Os.close(fd) }
        } catch (e: ErrnoException) {
            "$step 失败(${e.errno})"
        } catch (_: Exception) {
            "$step 失败"
        }
    }
    val udp = check(OsConstants.SOCK_DGRAM, InetAddress.getByAddress(ByteArray(4)))
    val tcp = check(OsConstants.SOCK_STREAM, LOOPBACK)
    return "本机自检 · UDP $udp · 回环 TCP $tcp"
}

internal class AndroidConnector(private val node: NasNode) : Connector {
    override suspend fun connect(
        config: HomeConfig, network: NetworkState, wifiOnly: Boolean, report: (String) -> Unit,
    ): HomePath {
        val vpn = if (network.vpn) "系统 VPN 在线" else "默认网络无 VPN"
        if (network.wifi && network.gateway != null) {
            report("检查家庭局域网 · $vpn")
            val lan = InetSocketAddress(network.gateway, config.site.port)
            try {
                probe(config.site, lan, 3500)
                return HomePath(NasRoute.LAN, lan, "局域网直连 · HTTPS 已验证 · $vpn")
            } catch (error: NasFailure) {
                if (!config.allowP2p) throw error
            }
        }
        if (!config.allowP2p) throw NasFailure(NasError.LAN)
        val handle = when {
            !config.selectMobile || network.wifi -> 0L
            wifiOnly -> throw NasFailure(NasError.WIFI_REQUIRED)
            network.mobileId == 0L -> throw NasFailure(NasError.MOBILE)
            else -> network.mobileId
        }
        val profile = requireNotNull(config.profile)
        val port = nativeCall { ServerSocket(0, 1, LOOPBACK).use { it.localPort } }
        val target = InetSocketAddress(LOOPBACK, port)
        var diagnostics = JoinDiagnostics(network, handle != 0L)
        fun direct(diagnose: Boolean = false) = nativeCall {
            val json = Native.collectNetworkInfos(4) ?: "{}"
            val joined = hasPeer(json)
            if (diagnose) diagnostics.observe(json, joined)
            homeConnections(json, profile.target) to joined
        }
        fun policy() = nativeCall {
            if (handle == 0L) true else {
                val count = Native.boundSockets()
                if (count < 0) throw NasFailure(NasError.POLICY)
                count > 0
            }
        }
        var started = false
        var retained = false
        fun stop() {
            runCatching {
                try {
                    if (started) Native.deleteNetworkInstance(node.instance)
                } finally { Native.selectNetwork(0) }
            }
        }
        fun start() = nativeCall {
            Native.selectNetwork(handle)
            check(Native.runNetworkInstance(profile.config(port, compact = true, node = node,
                address = config.customAddress ?: node.address, listenUdp = !diagnostics.compatibility)) == 0)
            started = true
        }
        val begin = SystemClock.elapsedRealtime()
        try {
            start()
            while (true) {
                currentCoroutineContext().ensureActive()
                val (connections, joined) = direct(diagnose = true)
                val elapsed = SystemClock.elapsedRealtime() - begin
                if (diagnostics.startupFailure != null) {
                    // 选网被拒绝时仍按原策略退出。仅必需的 UDP 监听被拒时重建一次，保留原超时。
                    policy()
                    if (!diagnostics.retryWithoutListener || elapsed >= 210_000 ||
                        node != NasNode.WATCH || !LoopbackPolicy.restricted(LoopbackPolicy.status())) {
                        diagnostics.socketCheck = localBindReport()
                        throw NasFailure(NasError.STARTUP).also { it.joinDiagnostics = diagnostics }
                    }
                    report("本机 UDP 监听受限，正在尝试兼容模式 · $vpn")
                    nativeCall { check(Native.deleteNetworkInstance(node.instance) == 0) }
                    started = false
                    currentCoroutineContext().ensureActive()
                    diagnostics = JoinDiagnostics(network, handle != 0L, compatibility = true)
                    start()
                    continue
                }
                if (elapsed >= 210_000) {
                    if (joined) throw NasFailure(NasError.DIRECT)
                    throw NasFailure(NasError.JOIN).also { it.joinDiagnostics = diagnostics }
                }
                if (policy() && connections.isNotEmpty()) {
                    val family = connections.mapNotNull(::connectionFamily).distinct().joinToString("+")
                    val label = listOf("家庭 P2P 直连", family, if (diagnostics.compatibility) "兼容模式" else "")
                        .filter(String::isNotEmpty).joinToString(" ")
                    report("$label · 正在验证 HTTPS 和 QUIC")
                    probe(config.site, target, 15_000) {
                        nativeCall {
                            val json = Native.callJsonRpc("api.instance.TcpProxyRpcService", "ListTcpProxyEntry",
                                "quic_src", """{"instance":{"instanceSelector":{"name":"${node.instance}"}}}""")
                            if (!quic(json ?: "{}")) throw NasFailure(NasError.QUIC)
                        }
                    }
                    val path = HomePath(NasRoute.P2P, target, "$label · 预检已观测 QUIC · $vpn", check = {
                        if (!policy() || direct().first.isEmpty()) throw NasFailure(NasError.DIRECT)
                    }, close = ::stop)
                    retained = true
                    return path
                }
                val stage = if (!joined) "等待协调节点" else if (diagnostics.compatibility)
                    "兼容模式已连接组网节点，等待家庭 P2P" else "已连接组网节点，等待家庭 P2P"
                val detail = if (joined) "" else "\n${diagnostics.summary()}"
                report("$stage · ${elapsed / 1000} / 210 秒 · $vpn$detail")
                delay(minOf(1000L, 210_000 - elapsed))
            }
        } finally {
            if (!retained) stop()
        }
    }
}
