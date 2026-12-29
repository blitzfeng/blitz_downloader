package com.blitz.downloader.probe

import android.content.Context
import android.net.*
import android.net.NetworkCapabilities.*
import android.os.SystemClock
import com.blitz.downloader.cloud.Account
import com.blitz.downloader.config.AiConnectionConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import java.net.SocketTimeoutException
import java.io.IOException

internal enum class Mode { NAS, AI, BOTH }
internal class Inputs(val profile: Profile?, val site: String, val user: String, val pass: String,
    val folder: String, val ai: AiConnectionConfig, val video: Boolean, val selectCell: Boolean, val compact: Boolean, val dualStack: Boolean,
    val speed: SpeedPlan)

internal fun safeError(t: Throwable, code: Int = 0): String = when {
    t is ProbeFailure -> t.hint
    t is LinkageError -> "原生库无法加载，请确认 ARM64 和安装版本"
    t is SSLException -> "TLS 校验失败，请核对域名和证书"
    t is SocketTimeoutException -> "网络请求超时"
    code in 300..399 -> "已拒绝重定向 HTTP $code"
    code >= 400 -> "HTTP $code，请核对账号、权限和路径"
    t is java.net.UnknownHostException -> "域名解析失败，请检查 VPN 的 DNS 规则"
    t is java.net.ConnectException -> "未能连接目标端口"
    t is IOException -> "网络或媒体响应不符合预期"
    else -> "未通过，请核对服务配置、模型权限与连接"
}

internal fun overlaps(start: Long, end: Long, otherStart: Long, otherEnd: Long) =
    start > 0 && otherStart > 0 && maxOf(start,otherStart) < minOf(end,otherEnd)

internal fun aiError(t: Throwable): String {
    val code = Regex("""HTTP (\d{3})\b""").find(t.message.orEmpty())?.groupValues?.get(1)?.toInt()
    return when (code) {
        401,403 -> "HTTP $code，检查密钥、区域或服务权限"
        404 -> "HTTP 404，检查模型 ID 和可用性"
        429 -> "HTTP 429，检查额度或请求频率"
        in 400..599 -> "模型服务 HTTP $code"
        else -> safeError(t)
    }
}

internal fun verdict(mode: Mode, ai: Boolean, nas: Boolean, overlap: Boolean, stable: Boolean) = when {
    mode == Mode.AI -> if (ai) "AI 基线通过" else "AI 基线失败"
    mode == Mode.NAS -> if (nas) "NAS 只读通过" else "NAS 未通过"
    !ai || !nas -> "并发未通过，请查看分项结果"
    !overlap -> "两端可用，但未采到 QUIC 与模型请求重叠"
    !stable -> "两端可用，VPN 连续性未确认"
    else -> "并发读与分析成功 · 仍需核对 AI 代理出口"
}

// JNI 使用固定实例名和进程级选网。页面重建后也要等上一轮退出并完成清理。
private val probeLock = Mutex()

internal suspend fun runProbeChecks(
    mode: Mode,
    ai: suspend () -> Unit,
    nas: suspend (ready: () -> Unit) -> Unit,
    aiStatus: (String) -> Unit,
    nasFailed: (Throwable) -> Unit
) = probeLock.withLock {
    supervisorScope {
        val ready = CompletableDeferred<Boolean>()
        val model = if (mode == Mode.NAS) null else async(Dispatchers.IO) {
            if (mode == Mode.BOTH && !ready.await()) {
                aiStatus("NAS 预检未通过，未发起 AI 请求")
                return@async
            }
            try {
                ai()
            } catch (e: TimeoutCancellationException) {
                aiStatus("超时")
            } catch (e: CancellationException) {
                aiStatus("已取消")
                throw e
            } catch (e: Exception) {
                aiStatus(aiError(e))
            }
        }
        if (mode != Mode.AI) {
            try {
                nas { ready.complete(true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                nasFailed(e)
            } finally {
                ready.complete(false)
            }
        }
        model?.await()
        Unit
    }
}

internal class Probe(private val context: Context, private val input: Inputs,
                     private val chart: (String,List<RatePoint>) -> Unit,
                     private val report: (String,String) -> Unit) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val interrupted = AtomicBoolean()
    private fun now() = SystemClock.elapsedRealtime()
    @Volatile private var firstAi = 0L
    @Volatile private var lastAi = 0L
    @Volatile private var aiOK = false
    @Volatile private var nasOK = false
    @Volatile private var concurrentRead = false
    @Volatile private var readClient: ReadOnlyNas? = null
    fun cancelReads() { readClient?.close() }

    private suspend fun ai() {
        val service = input.ai.service.displayName
        withTimeout(180000) {
            AiTest(context, input.ai, input.video,
                status = { report("AI","$service · $it") },
                cleanup = { report("文件清理",it) }
            ).analyze(begin = { firstAi = now() }, end = { lastAi = now() })
        }
        aiOK = true
        report("AI","$service · " + (if (input.video) "视频分析成功" else "识别正确，左 → 右") +
            " · "+(lastAi-firstAi)+" ms")
    }

    @Suppress("DEPRECATION")
    suspend fun run(mode: Mode) = supervisorScope {
        val original = cm.activeNetwork
        fun vpnActive() = original != null && cm.activeNetwork == original &&
            cm.getNetworkCapabilities(original)?.hasTransport(TRANSPORT_VPN) == true
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) { if (network == original) interrupted.set(true) }
            override fun onAvailable(network: Network) { if (network != original) interrupted.set(true) }
        }
        if (!vpnActive()) interrupted.set(true)
        cm.registerDefaultNetworkCallback(callback)
        try {
            report("网络",if (vpnActive()) "已检测到系统 VPN" else "未检测到系统 VPN，仅可作基线")
            if (mode != Mode.AI) report("模式","1.6 · " +
                (if (input.dualStack) "双栈 · " else "仅 IPv4 · ") +
                (if (input.selectCell) "指定移动网络" else "跟随系统分流") +
                (if (input.compact) " · 精简 STUN" else " · 默认 STUN"))
            try {
                runProbeChecks(mode, ::ai, nas = { ready -> readNas(mode, ready) },
                    aiStatus = { report("AI","${input.ai.service.displayName} · $it") },
                    nasFailed = ::nasFailed)
            } finally {
                readClient = null
            }
            val stable = vpnActive() && !interrupted.get()
            report("网络",if (stable) "系统 VPN 保持连接 · 请核对 VPN 分流" else "VPN 未开启或已切换，共存未验证")
            report("结果",verdict(mode,aiOK,nasOK,concurrentRead,stable))
        } finally { cm.unregisterNetworkCallback(callback) }
    }

    private fun nasFailed(e: Throwable) {
        nasOK = false
        if (readClient == null) report("组网","本轮建连已停止")
        val status = readClient?.code ?: 0
        report("NAS",when(status) {
            401 -> "账号或密码错误，请核对家庭网盘账号"
            403 -> "账号缺少 WebDAV 读取权限"
            404 -> "目录或视频不存在，请核对相对目录"
            else -> safeError(e,status)
        })
    }

    @Suppress("DEPRECATION")
    private suspend fun readNas(mode: Mode, ready: () -> Unit) {
        val handle = if (!input.selectCell) 0L else cm.allNetworks.firstOrNull { network ->
            cm.getNetworkCapabilities(network)?.let {
                it.hasCapability(NET_CAPABILITY_NOT_VPN) && it.hasTransport(TRANSPORT_CELLULAR) &&
                    it.hasCapability(NET_CAPABILITY_INTERNET)
            } == true
        }?.networkHandle ?: throw ProbeFailure("未找到移动数据，请关闭 Wi-Fi 并确认移动数据已开启")
        val visible = runCatching {
            cm.allNetworks.filter { n ->
                val caps = cm.getNetworkCapabilities(n)
                caps?.hasTransport(TRANSPORT_CELLULAR) == true && caps.hasCapability(NET_CAPABILITY_NOT_VPN)
            }.flatMap { n -> cm.getLinkProperties(n)?.linkAddresses.orEmpty() }.any { link ->
                val bytes = link.address.address
                bytes.size == 16 && (bytes[0].toInt() and 0xe0) == 0x20
            }
        }.getOrDefault(false)
        report("移动网",if (visible) "可见全球单播 IPv6 地址" else "未观测到公网 IPv6，可能受 VPN 限制")
        val tunnel = Tunnel(requireNotNull(input.profile),input.compact,input.dualStack) {
            report("链路",it)
        }
        val started = now()
        tunnel.run(handle,{ report("组网",it) },{ report("阶段",it) }) {
            val connectedAt = now()
            val p2pMs = connectedAt - started
            report("连接","P2P $p2pMs ms")
            val account = Account("https://"+input.site+":5245/dav/",input.user,input.pass)
            val job = currentCoroutineContext().job
            ReadOnlyNas(account,tunnel.port,{ job.ensureActive() }).use { client ->
                readClient = client
                report("NAS","正在只读查询视频目录")
                val file = client.sample(input.folder)
                val lookupMs = now() - connectedAt
                report("NAS","目录可读，正在校验视频首段及中段")
                val t = now()
                client.read(file,0,65536)
                val first = now()-t
                report("连接","P2P $p2pMs ms · HTTPS 选片 $lookupMs ms · 到首段完成 ${now()-started} ms")
                client.read(file,file.second/2,65536)
                report("NAS","首段与中段 206 通过 · 首段 $first ms")
                val plan = input.speed
                val levels = plan.groups(mode)
                val limit = plan.mib * 1048576L / levels.size
                val duration = plan.seconds * 1000L / levels.size
                report("方案",levels.joinToString("/") + " 路 · ${plan.kib} KiB · 每组 " +
                    "%.2f 秒或 %d MiB".format(duration/1000.0,limit/1048576L))
                val clock = java.text.SimpleDateFormat("HH:mm:ss",java.util.Locale.ROOT).apply {
                    timeZone = java.util.TimeZone.getTimeZone("GMT+08:00")
                }
                report("开始",clock.format(java.util.Date()) + " UTC+8")
                ready()
                var seen = true
                for ((index,lanes) in levels.withIndex()) {
                    job.ensureActive()
                    if (index == 1) {
                        val warm = now()
                        client.read(file,file.second/3,65536)
                        report("复用","同一隧道跳读 64 KiB · ${now()-warm} ms")
                    }
                    val label = "$lanes 路"
                    report("进度","第 ${index+1}/${levels.size} 组 · $label")
                    val startedAt = clock.format(java.util.Date())
                    val meter = ReadMeter(now(),limit,duration)
                    var quicSeen = false
                    pumpReads(lanes,file.second,plan.kib*1024,meter,::now,
                        read = { slice ->
                            client.read(file,slice.offset,slice.length,meter::progress)
                        },
                        overlap = { before,after ->
                            overlaps(firstAi,lastAi.takeIf { it > 0 } ?: after,before,after)
                        },
                        sample = {
                            val points = meter.sample(now())
                            chart(label,points)
                            if (!tunnel.connected()) throw ProbeFailure("家庭直连已中断，已停止读取")
                            val isQuic = runCatching { tunnel.quicActive() }.getOrDefault(false)
                            quicSeen = quicSeen || isQuic
                            if (isQuic && meter.overlapping() > 0) {
                                concurrentRead = true
                                report("重叠","AI 请求期间有 QUIC 读取 · 涉及 %.2f MiB 分段".format(meter.overlapping()/1048576.0))
                            }
                            report("传输",if (isQuic) "P2P · QUIC" else "P2P · QUIC 未确认")
                            report(label,meter.summary() + "\n" + meter.detail())
                        },abort = client::close)
                    val reason = if (meter.bytes >= limit) "流量上限" else "目标时长"
                    report(label,"$startedAt · " + meter.summary() + " · $reason" +
                        (if (quicSeen) " · QUIC" else " · QUIC 未确认") + "\n" + meter.detail())
                    seen = seen && quicSeen
                }
                report("进度","已完成 ${levels.size} 组")
                nasOK = seen
                report("组网",if (seen) "已确认 P2P + QUIC" else "直连可读，QUIC 未确认")
            }
        }
    }
}
