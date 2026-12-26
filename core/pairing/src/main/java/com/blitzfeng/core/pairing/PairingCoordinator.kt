package com.blitzfeng.core.pairing

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.*
import java.net.*
import java.security.MessageDigest

sealed class PairState {
    object Connecting : PairState()
    class Display(val qr: Invitation, val device: String, val code: String) : PairState()
    class Check(val device: String, val code: String, val ready: Boolean = false) : PairState()
    class Receiving(val device: String, val code: String) : PairState()
    object Sending : PairState()
    class Review(val candidate: Candidate) : PairState()
    object Verifying : PairState()
    object Committing : PairState()
    class End(val message: String) : PairState()
}

const val LAN_ERROR = "局域网无法直连或已断开，请检查 Wi-Fi、热点隔离和设备核对结果，或改用手动配置"
const val UNKNOWN = "未收到保存结果，请到东看看核对，勿重复发送"

/** 每次进入或刷新都创建新对象。同步区只负责状态和资源所有权，不等待用户或网络。 */
class PairingCoordinator internal constructor(
    private val now: () -> Long,
    private val route: () -> Lan?,
    private val accepts: (Lan, String) -> Boolean,
    private val handshakeMs: Int = 5000,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = now()
    private val current = MutableStateFlow<PairState>(PairState.Connecting)
    val state = current.asStateFlow()
    private var listener: ServerSocket? = null
    private var socket: Socket? = null
    @Volatile private var output: DataOutputStream? = null
    private var closed = false
    private var sent = false
    private var finishing = false
    @Volatile private var ioDeadline = Long.MAX_VALUE
    @Volatile private var lan: Lan? = null

    val seconds get() = ((started + 180000 - now()).coerceAtLeast(0) + 999) / 1000

    companion object {
        private fun create(context: Context, peer: String?): PairingCoordinator {
            val app = context.applicationContext
            return PairingCoordinator(SystemClock::elapsedRealtime, { localLan(app, peer) }, Lan::direct)
        }
        fun receive(context: Context, name: String) = create(context, null).apply { listen(name) }
        fun send(context: Context, qr: Invitation) = create(context, qr.ip).apply { connect(qr) }
    }

    private fun start(block: (Lan) -> Unit) {
        scope.launch {
            try {
                while (isActive) {
                    delay(250)
                    val active = lan
                    if (seconds == 0L || now() >= ioDeadline || active != null && route() != active) {
                        stop(LAN_ERROR)
                        break
                    }
                }
            } catch (_: Exception) { stop(LAN_ERROR) }
        }
        scope.launch {
            try {
                val selected = requireNotNull(route())
                lan = selected
                block(selected)
            } catch (_: Exception) { stop(LAN_ERROR) }
        }
    }

    @Synchronized private fun active() = !closed && seconds > 0
    @Synchronized private fun own(resource: Closeable) {
        if (!active()) {
            resource.close()
            error("closed")
        }
        when (resource) {
            is ServerSocket -> listener = resource
            is Socket -> socket = resource
        }
    }

    internal fun listen(name: String) = start { local ->
        val peer = Frame.Peer(name, random.nextInt(1000000).toString().padStart(6, '0'))
        val key = ReceiverKey(local.ip)
        val server = ServerSocket().also(::own)
        server.bind(InetSocketAddress(address(local.ip), 0), 1)
        check(server.localPort >= 1024)
        val qr = Invitation(local.ip, server.localPort, secret(), key.pin)
        synchronized(this) {
            check(active())
            current.value = PairState.Display(qr, name, peer.code)
        }
        while (active()) {
            val raw = server.accept().also(::own)
            if (!accepts(local, raw.inetAddress.hostAddress!!)) {
                raw.close()
                continue
            }
            ioDeadline = now() + handshakeMs
            val ssl = key.context.secure(raw, local.ip, false)
            val input = DataInputStream(ssl.inputStream)
            val hello = Frame.read(input) as Frame.Hello
            check(MessageDigest.isEqual(qr.ticket.toByteArray(), hello.ticket.toByteArray()))
            server.close()
            output = DataOutputStream(ssl.outputStream)
            write(peer)
            synchronized(this) {
                check(active())
                current.value = PairState.Check(name, peer.code)
            }
            ssl.soTimeout = 0
            val config = Frame.read(input) {
                check(current.value is PairState.Receiving)
                ssl.soTimeout = handshakeMs
                ioDeadline = now() + handshakeMs
            } as Frame.Config
            ioDeadline = Long.MAX_VALUE
            synchronized(this) {
                check(active() && current.value is PairState.Receiving)
                current.value = PairState.Review(config.input)
            }
            // 等待用户确认时持续读，断连或第二帧都撤销提交资格。
            ssl.soTimeout = 0
            input.read()
            stop(LAN_ERROR)
            break
        }
    }

    internal fun connect(qr: Invitation) = start { local ->
        check(accepts(local, qr.ip))
        val raw = Socket(Proxy.NO_PROXY).also(::own)
        local.bind(raw)
        ioDeadline = now() + handshakeMs
        raw.connect(InetSocketAddress(address(qr.ip), qr.port), handshakeMs)
        val ssl = senderContext(qr).secure(raw, qr.ip, true)
        output = DataOutputStream(ssl.outputStream)
        write(Frame.Hello(qr.ticket))
        ioDeadline = now() + handshakeMs
        val input = DataInputStream(ssl.inputStream)
        val peer = Frame.read(input) as Frame.Peer
        ioDeadline = Long.MAX_VALUE
        synchronized(this) {
            check(active())
            current.value = PairState.Check(peer.device, peer.code)
        }
        ssl.soTimeout = 0
        check(Frame.read(input) {
            ssl.soTimeout = handshakeMs
            ioDeadline = now() + handshakeMs
        } === Frame.Ready)
        ssl.soTimeout = 0
        ioDeadline = Long.MAX_VALUE
        synchronized(this) {
            check(active())
            current.value = PairState.Check(peer.device, peer.code, true)
        }
        val receipt = Frame.read(input) {
            check(current.value === PairState.Verifying)
            ioDeadline = now() + handshakeMs
            ssl.soTimeout = handshakeMs
        } as Frame.Result
        stop(receipt.status.hint, certain = true)
    }

    private fun write(frame: Frame) = write(frame.encode())

    private fun write(frame: EncodedFrame, configuration: Boolean = false) {
        check(active() && route() == lan)
        val stream = synchronized(this) {
            check(active())
            val out = requireNotNull(output)
            ioDeadline = now() + handshakeMs
            if (configuration) {
                // 从即将写入帧头开始，断线已无法确定对端是否收到配置。
                sent = true
                current.value = PairState.Verifying
            }
            out
        }
        frame.write(stream)
        ioDeadline = Long.MAX_VALUE
    }

    @Synchronized fun allow() {
        val check = current.value as? PairState.Check ?: return
        if (check.ready || !active() || listener == null) return
        current.value = PairState.Receiving(check.device, check.code)
        scope.launch {
            try { write(Frame.Ready) } catch (_: Exception) { stop(LAN_ERROR) }
        }
    }

    fun submit(input: Candidate) {
        val ready = current.value as? PairState.Check ?: return
        if (!ready.ready || !active()) return
        // 在占用发送资格之前完成 JSON 转义和严格 UTF-8 编码，可原地纠正输入。
        val encoded = try {
            Frame.Config(input).encode()
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw InvalidConfigFrame()
        } catch (_: IllegalArgumentException) {
            throw InvalidConfigFrame()
        }
        synchronized(this) {
            if (current.value !== ready || !active()) return
            current.value = PairState.Sending
        }
        scope.launch {
            try { write(encoded, configuration = true) } catch (_: Exception) { stop(LAN_ERROR) }
        }
    }

    @Synchronized fun verify(): Candidate? {
        val candidate = (current.value as? PairState.Review)?.candidate ?: return null
        if (!active()) return null
        current.value = PairState.Verifying
        return candidate
    }

    @Synchronized fun verifying() = active() && !sent && current.value === PairState.Verifying

    // 由接收仓库持有写锁时调用。通过后即使手机离开也以本机原子写入结果为准。
    @Synchronized fun beginCommit(): Boolean {
        if (!active() || finishing || sent || current.value !== PairState.Verifying ||
            runCatching { route() }.getOrNull() != lan || seconds == 0L) return false
        current.value = PairState.Committing
        return true
    }

    @Synchronized fun finish(result: Outcome, detail: String = result.hint) {
        if (sent || finishing || (current.value !== PairState.Committing &&
                (current.value !== PairState.Verifying || result == Outcome.SAVED))) return
        finishing = true
        current.value = PairState.End(detail)
        scope.launch {
            try { write(Frame.Result(result)) } catch (_: Exception) {
                // 回执丢失不回滚本机配置。
            } finally { stop(detail, certain = true) }
        }
    }

    @Synchronized private fun stop(reason: String, certain: Boolean = false) {
        if (closed) return
        closed = true
        if (!finishing && current.value !== PairState.Committing) {
            current.value = PairState.End(when {
                certain -> reason
                sent -> UNKNOWN
                seconds == 0L -> Outcome.EXPIRED.hint
                else -> reason
            })
        }
        scope.cancel()
        runCatching { listener?.close() }
        runCatching { socket?.close() }
        output = null
        socket = null
        listener = null
    }

    override fun close() = stop(Outcome.REJECTED.hint)
}
