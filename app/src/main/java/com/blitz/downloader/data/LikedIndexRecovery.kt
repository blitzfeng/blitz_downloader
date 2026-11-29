package com.blitz.downloader.data

import androidx.room.withTransaction
import com.blitz.downloader.config.AppConfig
import com.blitz.downloader.data.db.LikedRecoveryHint
import com.blitz.downloader.data.db.IndexedRecoveryItem
import com.blitz.downloader.model.RecoveryDetail
import com.blitz.downloader.model.RecoveryNames
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class IndexMatchProgress(
    val checking: Boolean = true, val checked: Int = 0, val processed: Int = 0, val total: Int = 0,
    val added: Int = 0, val updated: Int = 0, val review: Int = 0, val hints: Int = 0,
)

/** 使用本地点赞索引做两遍有界分页。第一遍查重，第二遍写回并保存每个已完成的小批次。 */
internal class LikedIndexRecovery(private val repo: MediaRecoveryRepository) {
    private val dao = repo.db.likedRecoveryDao()

    suspend fun authors(owner: String, offset: Int, limit: Int): List<com.blitz.downloader.data.db.IndexedAuthorHint> {
        val session = repo.dao.lastCompleteScan()?.sessionId ?: return emptyList()
        return dao.authors(likedListIndexSourceKey(owner), scanKey(session, repo.scope()), session, limit, offset)
    }

    private fun scanKey(session: String, scope: String) = "$session:$scope"

    suspend fun run(owner: String, guard: () -> Unit, fromBeginning: Boolean = false,
                    progress: suspend (IndexMatchProgress) -> Unit) {
        val source = likedListIndexSourceKey(owner)
        val end = repo.db.likedListIndexDao().getSession(source)?.nextSourcePosition ?: 0
        if (end <= 0) { progress(IndexMatchProgress(checking = false)); return }
        val started = System.currentTimeMillis()
        val scope = repo.scope()
        check(scope.isNotEmpty()) { "请先登录，再匹配已索引作品" }
        val job = currentCoroutineContext()
        val grant = repo.access.authorizationRevision
        val verify = {
            job.ensureActive()
            guard()
            check(scope == repo.scope()) { "登录状态已变化，请重新匹配" }
            check(grant == repo.access.authorizationRevision) { "目录授权已变化，请重新匹配" }
        }
        verify()
        repo.initialize()
        repo.access.list(RecoveryNames.root)
        if (repo.dao.lastCompleteScan() == null) repo.scan()
        val session = checkNotNull(repo.dao.lastCompleteScan()).sessionId
        val scan = scanKey(session, scope)
        if (fromBeginning) {
            repo.db.withTransaction {
                verify()
                repo.completeSession(session)
                dao.queueRematch(source, scan, scope, end, started)
            }
        }
        if (dao.page(source, scan, scope, -1, end, started, false, 1).isEmpty()) {
            progress(IndexMatchProgress(checking = false))
            return
        }
        val index = ListPageRecovery.open(repo, session)
        val firstClaim = mutableMapOf<String, String>()
        val contested = mutableSetOf<String>()
        var state = IndexMatchProgress()

        suspend fun walk(includeHints: Boolean, consume: suspend (List<IndexedRecoveryItem>) -> Unit) {
            var after = -1L
            while (true) {
                verify()
                repo.completeSession(session)
                val rows = dao.page(source, scan, scope, after, end, started, includeHints, 50)
                if (rows.isEmpty()) break
                consume(rows)
                after = rows.last().sourcePosition
            }
        }

        walk(includeHints = true) { rows ->
            for (row in rows) {
                val detail = detail(row, scope) ?: continue
                for (file in index.availableVideos(detail)) {
                    val first = firstClaim.getOrPut(file.logicalPath) { detail.awemeId }
                    if (first != detail.awemeId) contested += file.logicalPath
                }
            }
            state = state.copy(checked = state.checked + rows.size, total = state.total + rows.count { it.matchedScan != scan })
            progress(state)
        }
        state = state.copy(checking = false)
        progress(state)
        val relation = RecoveryListSource(if (owner == AppConfig.MY_SEC_USER_ID) DownloadSourceType.LIKE else DownloadSourceType.POST)
        walk(includeHints = false) { rows ->
            val restored = dao.restoredIds(rows.map { it.awemeId }).toSet()
            val hints = mutableMapOf<String, List<LikedRecoveryHint>>()
            val fresh = mutableMapOf<Long, MutableList<Pair<RecoveryDetail, RecoveryRelation>>>()
            for (row in rows) {
                val detail = detail(row, scope) ?: continue
                if (detail.awemeId !in restored && !index.hasLocalVideo(detail)) continue
                val observed = row.recoveryObservedAt
                if (observed != null && repo.withinRecoveryWindow(observed) && detail.durationMs > 0 &&
                    detail.authorId.isNotBlank() && detail.author.isNotBlank() && detail.createTime > 0) {
                    fresh.getOrPut(observed) { mutableListOf() }.add(detail to relation.relation(row.userDigged, row.collectStat))
                } else {
                    val paths = index.availableVideos(detail).map { LikedRecoveryHint(source, row.awemeId, it.logicalPath) }
                    if (paths.isNotEmpty()) hints[row.awemeId] = paths
                }
            }
            for ((time, observed) in fresh) {
                val page = LoadedRecoveryPage(observed.map { it.first }, "点赞索引/$owner", scope, time,
                    observed.associate { it.first.awemeId to it.second })
                val totals = index.process(page, verify, emptyMap(), contested) { _, _ -> }
                state = state.copy(added = state.added + totals.added, updated = state.updated + totals.updated,
                    review = state.review + totals.review)
            }
            repo.db.withTransaction {
                verify()
                index.checkAuthorAliases()
                repo.completeSession(session)
                val marked = rows.filter { row ->
                    dao.mark(source, row.awemeId, row.sourcePosition, row.recoveryObservedAt, scan) == 1
                }.map { it.awemeId }
                if (marked.isNotEmpty()) {
                    dao.clearHints(source, marked)
                    dao.addHints(marked.flatMap { hints[it].orEmpty() })
                }
            }
            state = state.copy(processed = state.processed + rows.size, hints = state.hints + hints.size)
            progress(state)
        }
    }

    private fun detail(row: IndexedRecoveryItem, scope: String): RecoveryDetail? {
        if (row.isPhoto || RecoveryNames.workId(row.awemeId) != row.awemeId) return null
        if (row.recoveryObservedAt == null) {
            return RecoveryDetail(row.awemeId, "video", row.authorNickname, row.authorSecUserId,
                row.description, row.createTime, 0, 0, 0)
        }
        if (row.recoveryScope != scope) return null
        return row.recoveryDetailJson?.let { repo.gson.fromJson(it, RecoveryDetail::class.java) }
            ?.takeIf { it.awemeId == row.awemeId && it.mediaType == "video" }
    }
}
