package com.blitzfeng.blitzwatch.data.library

import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// 同一进程中按主线程提交顺序执行，页面销毁不取消已受理的最后一个检查点。
// 会话交接只拒绝旧监听器之后的提交，不能丢掉交接前的短片和退出事件。
private object Writes {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile var active: Any? = null
    private var tail: Job? = null

    @Synchronized fun <T> submit(block: suspend () -> T): Deferred<T> {
        val before = tail
        return scope.async {
            before?.join()
            block()
        }.also { tail = it }
    }
}

internal class ViewingStore(
    private val database: () -> WatchDatabase,
    private val state: () -> LibraryState,
) {
    private fun authorized(id: String, session: Long): Boolean {
        val current = state()
        return current.session == session && !current.loginRequired &&
            current.revision?.localId == id && current.revision.scope == current.scope
    }

    fun begin(): Any = Any().also { Writes.active = it }

    fun record(token: Any, session: Long, point: PlaybackPoint, round: Round, localCopy: Boolean = false, verified: Asset? = null): Deferred<Boolean> {
        if (Writes.active !== token || !authorized(point.localId, session)) return CompletableDeferred(false)
        return Writes.submit {
            if (!authorized(point.localId, session)) false else {
                database().saveViewing(point, round, localCopy, verified)
                true
            }
        }
    }

    // 冷启动尚未出帧就失焦，只撤回旧断点的自动播放意图，不能产生一次新观看。
    fun interrupt(token: Any, session: Long, point: PlaybackPoint) {
        if (Writes.active !== token || !authorized(point.localId, session)) return
        Writes.submit {
            val db = database()
            db.withTransaction {
                val dao = db.viewing()
                if (authorized(point.localId, session) && dao.point(point.localId, point.purpose) == point) {
                    dao.write(point.copy(intent = PlayIntent.INTERRUPTED))
                }
            }
        }
    }

    fun clear(id: String, session: Long, progress: Boolean): Deferred<Boolean> {
        if (!authorized(id, session)) return CompletableDeferred(false)
        Writes.active = null
        return Writes.submit {
            val db = database()
            db.withTransaction {
                if (!authorized(id, session)) return@withTransaction false
                db.viewing().clearHistory(id)
                if (progress) db.viewing().clearProgress(id)
                true
            }
        }
    }

    suspend fun flush() = Writes.submit { Unit }.await()

    fun observe(id: String, session: Long = state().session, purpose: String = RECENT) =
        database().viewing().observe(id, purpose)
            .map { it.takeIf { authorized(id, session) } }.distinctUntilChanged()
    fun history(id: String, session: Long = state().session) = database().viewing().history(id)
        .map { if (authorized(id, session)) it else emptyList() }
    fun watchedCount(id: String, session: Long = state().session) = database().viewing().watchedCount(id)
        .map { if (authorized(id, session)) it else 0 }.distinctUntilChanged()

    suspend fun card(id: String, video: String): HomeVideo? {
        val session = state().session
        if (!authorized(id, session)) return null
        return database().viewing().card(id, video)?.takeIf { authorized(id, session) }
    }

    suspend fun restore(point: PlaybackPoint, session: Long): Round? = withContext(Dispatchers.IO) {
        if (!authorized(point.localId, session)) return@withContext null
        database().round(point)?.takeIf { authorized(point.localId, session) }
    }
}
