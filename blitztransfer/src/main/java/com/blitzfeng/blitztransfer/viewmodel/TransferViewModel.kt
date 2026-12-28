package com.blitzfeng.blitztransfer.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.blitzfeng.blitztransfer.data.*
import com.blitzfeng.blitztransfer.net.FileChannel
import com.blitzfeng.blitztransfer.net.Header
import com.blitzfeng.core.pairing.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

import java.net.SocketTimeoutException

data class Progress(val file: Header, val bytes: Long, val index: Int, val total: Int)
data class Browser(val path: List<DocumentItem>, val entries: List<DocumentItem>? = null)
data class State(
    val receiving: Boolean = false,
    val active: Boolean = false,
    val qr: Bitmap? = null,
    val connected: Boolean = false,
    val progress: Progress? = null,
    val queue: List<DocumentItem> = emptyList(),
    val received: List<ReceivedFile> = emptyList(),
    val message: String? = null,
    val browser: Browser? = null,
)

class TransferViewModel(app: Application) : AndroidViewModel(app) {
    private val resolver = app.contentResolver
    private val inbox = DownloadInbox(app)
    private val current = MutableStateFlow(State())
    val state = current.asStateFlow()
    private var browsing: Job? = null
    private var session: Session? = null

    private val initialized = viewModelScope.launch(Dispatchers.IO) {
        inbox.cleanup()
        refresh()
    }

    @Synchronized private fun refresh() {
        try {
            val files = inbox.files()
            current.update { it.copy(received = files) }
        } catch (_: Exception) {
            message("无法读取下载目录，请在系统文件管理器中查看 $DOWNLOAD_PATH")
        }
    }

    fun refreshReceived() {
        viewModelScope.launch(Dispatchers.IO) { refresh() }
    }

    fun message(value: String) = current.update { it.copy(message = value) }

    fun add(uris: List<Uri>) {
        if (uris.isEmpty()) return message("没有可读取的文件，请选择文件后重试")
        if (state.value.receiving && state.value.active) return message("请先断开接收，再分享文件")
        browse(emptyList())
        current.update { it.copy(receiving = false, message = null) }
        viewModelScope.launch {
            val rows = withContext(Dispatchers.IO) {
                uris.distinct().mapNotNull { runCatching { resolver.describe(it) }.getOrNull() }
            }
            current.update { it.copy(queue = (it.queue + rows).distinctBy(DocumentItem::uri)) }
            if (rows.size != uris.distinct().size) message("部分文件无法读取，请重新选择")
        }
    }

    fun toggle(item: DocumentItem) {
        if (state.value.progress != null) return
        current.update { state ->
            val exists = state.queue.any { it.uri == item.uri }
            state.copy(queue = if (exists) state.queue.filterNot { it.uri == item.uri } else state.queue + item,
                message = null)
        }
    }

    fun tree(uri: Uri) {
        val root = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        browse(listOf(DocumentItem(root, "所选目录", folder = true)))
    }

    fun browse(path: List<DocumentItem>) {
        browsing?.cancel()
        current.update { it.copy(browser = if (path.isEmpty()) null else Browser(path)) }
        if (path.isEmpty()) return
        browsing = viewModelScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) { resolver.children(path.last().uri) }
                current.update { it.copy(browser = Browser(path, entries)) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                current.update { it.copy(browser = null, message = "目录无法读取，请重新选择") }
            }
        }
    }

    fun role(receive: Boolean) {
        if (state.value.active) return
        current.update { it.copy(receiving = receive, message = null) }
        if (receive) refreshReceived()
    }

    fun scan(raw: String) {
        val invitation = TransferInvitation.parse(raw) ?: return message("请扫描闪传接收页的二维码")
        start(invitation)
    }

    fun start(invitation: TransferInvitation? = null) {
        if (session != null) return
        if (invitation == null && !getApplication<Application>().canSaveDownloads()) {
            return message("需要存储权限才能保存到 $DOWNLOAD_PATH")
        }
        val next = Session()
        session = next
        current.update { it.copy(active = true, receiving = invitation == null, message = null) }
        next.run(invitation)
    }

    fun send() {
        val active = session ?: return
        val state = state.value
        if (!state.connected || state.receiving || state.progress != null || state.queue.isEmpty()) return
        current.update { it.copy(progress = Progress(state.queue.first().header, 0, 1, state.queue.size), message = null) }
        active.batches.trySend(state.queue)
    }

    fun disconnect(reason: String? = null) {
        session?.close()
        session = null
        current.update { it.copy(active = false, qr = null, connected = false, progress = null, message = reason) }
    }

    override fun onCleared() {
        session?.close()
    }

    private inner class Session {
        private val link = TransferLink(getApplication<Application>())
        val batches = Channel<List<DocumentItem>>(1)
        private var worker: Job? = null
        @Volatile private var lastActivity = SystemClock.elapsedRealtime()

        fun close() {
            batches.close()
            worker?.cancel()
            link.close()
        }

        // 只允许当前会话更新界面，断开后迟到的回调不能覆盖下一次连接。
        private fun publish(change: (State) -> State) {
            viewModelScope.launch { if (session === this@Session) current.update(change) }
        }

        fun run(invitation: TransferInvitation?) {
            worker = viewModelScope.launch(Dispatchers.IO) {
                initialized.join()
                try {
                    link.use {
                        val socket = if (invitation != null) link.connect(invitation) else link.listen { qr ->
                            val image = Bitmap.createBitmap(qr.pixels(), PairingQr.SIZE, PairingQr.SIZE, Bitmap.Config.ARGB_8888)
                            publish { it.copy(qr = image) }
                        }
                        publish { it.copy(connected = true, qr = null) }
                        lastActivity = SystemClock.elapsedRealtime()
                        // SO_TIMEOUT 只约束读操作，网络中断时还需要主动关闭阻塞的写操作。
                        launch {
                            while (isActive) {
                                delay(5000)
                                if (SystemClock.elapsedRealtime() - lastActivity > 60_000) link.close()
                            }
                        }
                        val channel = FileChannel(socket.inputStream, socket.outputStream)
                        while (isActive) {
                            if (invitation == null) receive(channel) else sendNext(channel)
                            lastActivity = SystemClock.elapsedRealtime()
                        }
                    }
                } catch (e: Exception) {
                    coroutineContext.cancelChildren()
                    viewModelScope.launch failure@{
                        if (session !== this@Session) return@failure
                        val s = state.value
                        disconnect(when {
                            e is NoLocalNetwork -> "请连接同一 Wi-Fi 或手机热点，关闭 VPN 后重试"
                            e is InsufficientSpace -> "接收端存储空间不足，请清理后重试"
                            e is SocketTimeoutException && s.qr != null -> "二维码已过期，请重新生成"
                            s.progress != null && !s.receiving -> "发送中断，请核对接收列表和源文件后重新扫码"
                            s.progress != null -> "接收中断，请检查网络和可用空间后重试"
                            s.connected -> "连接已断开，可重新扫码"
                            else -> "无法连接，请刷新二维码，检查两端网络和热点隔离设置"
                        })
                    }
                }
            }
        }

        private fun progress(file: Header, index: Int = 1, total: Int = 1): (Long) -> Unit {
            var last = 0L
            return { count ->
                lastActivity = SystemClock.elapsedRealtime()
                if (count == 0L || lastActivity - last >= 150 || count == file.size) {
                    last = lastActivity
                    publish { it.copy(progress = Progress(file, count, index, total)) }
                }
            }
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        private suspend fun sendNext(channel: FileChannel) {
            val batch = select<List<DocumentItem>?> {
                batches.onReceive { it }
                onTimeout(5000) { null }
            } ?: return channel.ping()
            batch.forEachIndexed { index, item ->
                currentCoroutineContext().ensureActive()
                val report = progress(item.header, index + 1, batch.size)
                report(0)
                checkNotNull(resolver.openInputStream(item.uri)).use { channel.send(item.header, it, report) }
                publish { it.copy(queue = it.queue - item) }
            }
            publish { it.copy(progress = null, message = "对方已保存 ${batch.size} 个文件") }
        }

        private fun receive(channel: FileChannel) {
            channel.receive { file, copy ->
                val report = progress(file)
                report(0)
                val saved = inbox.save(file) { copy(it, report) }
                publish { it.copy(progress = null, message = "已收到 ${saved.name}",
                    received = listOf(saved) + it.received.filterNot { row -> row.uri == saved.uri }) }
            }
        }
    }
}
