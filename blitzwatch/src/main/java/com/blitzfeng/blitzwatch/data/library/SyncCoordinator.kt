package com.blitzfeng.blitzwatch.data.library

import androidx.room.withTransaction
import com.blitzfeng.blitzwatch.data.connection.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

internal data class SyncStatus(val id: String = "", val stage: String = "", val issue: SyncIssue? = null,
    val session: Long = 0, val result: String? = null)

// 每次切换独占一个消费协程，短时间内的触发只保留一次补跑。
internal class SyncCoordinator(
    owner: CoroutineScope, private val database: () -> WatchDatabase, private val media: StateFlow<LibraryState>,
    private val connect: suspend (LibraryScope) -> PlaylistSession,
) {
    private val status = MutableStateFlow(SyncStatus())
    val state = status.asStateFlow()
    @Volatile private var signals: Channel<String>? = null
    private var activation = "启动"
    fun activate(saved: Boolean) {
        activation = if (saved) "保存配置" else "启动"
        if (saved) trigger(activation)
    }
    fun trigger(reason: String) { signals?.trySend(reason) }

    init {
        owner.launch {
            media.map { state -> state.revision?.localId?.takeUnless { state.loginRequired } to state.session }
                .distinctUntilChanged().collectLatest { (id, ticket) ->
                    signals = null
                    status.value = SyncStatus()
                    if (id == null) return@collectLatest
                    val channel = Channel<String>(Channel.CONFLATED)
                    signals = channel
                    val scope = requireNotNull(media.value.scope)
                    fun valid() = media.value.let {
                        it.session == ticket && it.revision?.localId == id && it.scope == scope && !it.loginRequired
                    }
                    val db = database()
                    coroutineScope {
                        launch {
                            var last = 0L
                            var first = true
                            db.sync().latest(id).distinctUntilChanged().catch { status.value = SyncStatus(id, issue = SyncIssue.STORAGE, session = ticket) }
                                .collect { seq ->
                                    if (seq != null && seq > last) {
                                        if (!first) channel.trySend("编辑")
                                        last = seq
                                    }
                                    first = false
                                }
                        }
                        channel.trySend(activation)
                        for (event in channel) {
                            status.value = SyncStatus(id, "准备同步", session = ticket)
                            delay(180)
                            val reason = channel.tryReceive().getOrNull() ?: event
                            if (!valid()) break
                            status.value = SyncStatus(id, "检查身份", session = ticket)
                            var issue: SyncIssue? = null
                            val summary = try {
                                withContext(Dispatchers.IO) {
                                    PlaylistSync(db, id, connect(scope), ::valid) {
                                        status.value = SyncStatus(id, it, session = ticket)
                                    }.run()
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (e: Exception) {
                                issue = when (e) {
                                    is SyncFailure -> e.issue
                                    is ConnectionFailure -> if (e.problem in listOf(Problem.EXPIRED, Problem.UNLOCK,
                                        Problem.ACCOUNT, Problem.LOGIN)) SyncIssue.LOGIN else SyncIssue.NETWORK
                                    else -> SyncIssue.STORAGE
                                }
                                issue.hint
                            }
                            if (!valid()) break
                            status.value = SyncStatus(id, issue = issue, session = ticket, result = summary)
                            try {
                                db.withTransaction {
                                    db.sync().log(SyncRecord(localId = id, at = System.currentTimeMillis(),
                                        reason = reason, summary = summary))
                                    db.sync().trim(id)
                                }
                            } catch (e: Exception) {
                                currentCoroutineContext().ensureActive()
                                status.value = SyncStatus(id, issue = SyncIssue.STORAGE, session = ticket)
                            }
                        }
                    }
                }
        }
    }
}
