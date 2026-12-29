package com.blitzfeng.blitzwatch.data.library

import androidx.annotation.MainThread
import com.blitzfeng.blitzwatch.data.connection.ConnectionFailure
import com.blitzfeng.blitzwatch.data.connection.LibraryRequest
import com.blitzfeng.blitzwatch.data.connection.LibraryScope
import com.blitzfeng.blitzwatch.data.connection.Problem
import com.blitzfeng.blitzwatch.data.connection.HomeIndex
import com.blitzfeng.blitzwatch.data.connection.homeSource
import com.blitzfeng.blitzwatch.data.connection.shortLibraryId
import com.blitzfeng.blitzwatch.data.VideoCatalog
import com.blitz.core.cloud.PublicCommit
import com.blitzfeng.blitzwatch.data.connection.fail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LibraryState(
    val scope: LibraryScope? = null,
    val count: Int? = null,
    val successMs: Long? = null,
    val loading: Boolean = false,
    val checking: Boolean = false,
    val problem: Problem? = null,
    val added: Int = 0,
    val revision: HomeRevision? = null,
    val session: Long = 0,
    val checked: Boolean = false,
) {
    val busy get() = loading || checking
    val loginRequired get() = problem == Problem.UNLOCK || problem == Problem.EXPIRED || problem == Problem.ACCOUNT
}

/** 入口随 ViewModel 生命周期运行。先交付本机结果，再在同一任务中检查，自动与手动共用一个请求。 */
internal class MediaLibraryRepository(
    private val owner: CoroutineScope,
    private val database: () -> WatchDatabase,
    private val begin: suspend (LibraryScope) -> LibraryRequest,
    private val checkOnStart: suspend () -> Boolean,
) {
    private val current = MutableStateFlow(LibraryState())
    val state = current.asStateFlow()
    var sync: SyncCoordinator? = null
    var loadHome: (suspend (LibraryScope) -> HomeIndex)? = null
    var loadShort: (suspend (LibraryScope, (PublicCommit) -> Boolean) -> VideoCatalog?)? = null
    fun syncDao() = database().sync()
    val viewing = ViewingStore(database) { current.value }
    fun playlists(revision: HomeRevision, session: Long) =
        PlaylistRepository(database, revision, session) { current.value }
    private var pending: Job? = null
    @Volatile private var generation = 0L

    private suspend fun <T> read(revision: HomeRevision, load: suspend WatchDatabase.() -> T?): T? {
        val request = generation
        if (state.value.revision != revision) return null
        val result = withContext(Dispatchers.IO) { database().load() }
        return result.takeIf { generation == request && state.value.revision == revision }
    }

    suspend fun window(revision: HomeRevision, index: Int, anchor: String?, query: VideoQuery) =
        read(revision) { this.window(revision, index, anchor, query) }

    suspend fun orderedIds(revision: HomeRevision, query: VideoQuery) =
        read(revision) { this.orderedIds(revision, query) }

    suspend fun film(revision: HomeRevision, videoId: String) =
        read(revision) { this.film(revision, videoId) }

    suspend fun suggestions(revision: HomeRevision, query: VideoQuery) =
        read(revision) { this.suggestions(revision, query) }

    suspend fun preview(revision: HomeRevision, query: VideoQuery) =
        read(revision) { this.preview(revision, query) }

    suspend fun candidates(revision: HomeRevision, query: VideoQuery, facet: Facet) =
        read(revision) { this.candidates(revision, query, facet) }

    @MainThread
    fun activate(scope: LibraryScope?, saved: Boolean) {
        generation++
        pending?.cancel()
        val previous = current.value
        val session = if (previous.scope == scope) previous.session else previous.session + 1
        current.value = if (previous.scope == scope && scope != null) previous.copy(loading = true)
            else LibraryState(scope, loading = scope != null, session = session)
        sync?.activate(saved)
        if (scope != null) runCheck(scope, startup = !saved)
    }

    @MainThread
    fun refresh() {
        val scope = current.value.scope ?: return
        if (pending?.isActive == true) return
        current.value = current.value.copy(checking = true, checked = false)
        runCheck(scope, startup = false)
    }

    @MainThread
    fun consumeAdded(scope: LibraryScope): Int {
        val before = current.value
        if (scope != before.scope || before.added == 0) return 0
        current.value = before.copy(added = 0)
        return before.added
    }

    private fun runCheck(scope: LibraryScope, startup: Boolean) {
        val request = generation
        pending = owner.launch {
            try {
                val db = withContext(Dispatchers.IO) { database() }
                val base = db.library().baseline(scope)
                if (generation != request) return@launch
                val local = base.library?.takeIf { base.complete }
                // 首次选择的家庭库可能在导入前被打断。没有完整快照时仍需完成首次加载。
                val check = !startup || (scope.shortLibraryId != null && local == null) || checkOnStart()
                if (generation != request) return@launch
                current.value = LibraryState(
                    scope, local?.counts?.videos, local?.successMs, checking = check,
                    problem = if (!check && local == null && base.library != null) Problem.DATABASE else null,
                    added = current.value.added,
                    revision = local?.revision, session = current.value.session,
                )
                if (!check) return@launch
                val (applied, added) = withContext(Dispatchers.IO) {
                    if (scope.homeSource != null) {
                        val edition = requireNotNull(loadHome)(scope)
                        val last = base.library
                        val same = last?.versionId == edition.version
                        if (same && last?.sha256 != edition.digest) fail(Problem.REVISION)
                        val sequence = (last?.sequence ?: 0L) + if (same) 0 else 1
                        val delta = if (same && base.complete) Changes(requireNotNull(last), 0)
                            else db.library().compare(scope, base, sequence, edition.version, edition.digest,
                                edition.size, edition.videos, home = true)
                        if (request != generation) fail(Problem.UNLOCK)
                        return@withContext db.commit(base, delta) to delta.added
                    }
                    val access = if (scope.shortLibraryId == null) begin(scope) else null
                    val catalog = if (access != null) access.load(base::needsCatalog)
                        else requireNotNull(loadShort)(scope, base::needsCatalog)
                    val delta = if (catalog != null) db.library().compare(scope, base, catalog)
                        else Changes(requireNotNull(local), 0)
                    if (access == null) {
                        if (request != generation) fail(Problem.UNLOCK)
                        return@withContext db.commit(base, delta) to delta.added
                    }
                    var result: Library? = null
                    access.commitIfCurrent { result = db.commit(base, delta) }
                    requireNotNull(result) to delta.added
                }
                if (request == generation) {
                    current.value = LibraryState(scope, applied.counts.videos, applied.successMs, added = added,
                        revision = applied.revision, session = current.value.session, checked = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (request == generation) {
                    val problem = (e as? ConnectionFailure)?.problem ?: Problem.DATABASE
                    current.value = current.value.copy(loading = false, checking = false, problem = problem, added = 0)
                }
            }
        }
    }
}
