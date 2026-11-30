package com.blitz.downloader.data

import androidx.room.withTransaction
import com.blitz.downloader.data.db.*
import com.blitz.downloader.model.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import java.util.UUID

/** 一个完整扫描对应一份可跨页复用的索引。所有文件读取均由调用方安排在 IO 线程。 */
internal class ListPageRecovery private constructor(
    private val repo: MediaRecoveryRepository,
    val session: String,
    files: List<RecoveryFile>,
    private val aliases: RecoveryAuthorAliases,
) {
    companion object {
        suspend fun open(repo: MediaRecoveryRepository, session: String) =
            ListPageRecovery(repo, session, repo.dao.files(session), repo.dao.loadAuthorAliases())
    }

    private val indexedFileCount = files.size

    suspend fun checkIndexCurrent() {
        check(aliases.rows == dao.authorAliases().first()) { "作者关联已变化，请重新提交匹配" }
        check(dao.scannedFileCount(session) == indexedFileCount) { "扫描清单已变化，请重新打开列表匹配" }
    }

    private val index = ListRecoveryIndex(files, aliases)
    private val durations = RecoveryVideoDurations(repo.access)
    private val grantRevision = repo.access.authorizationRevision
    private val dao = repo.dao

    fun hasLocalVideo(detail: RecoveryDetail) = index.videos(detail).isNotEmpty()

    suspend fun availableVideos(detail: RecoveryDetail): List<RecoveryFile> {
        val local = index.videos(detail).filterNot { it.referenced }
        if (local.isEmpty() || repo.db.downloadedVideoDao().getByAwemeId(detail.awemeId) != null) return emptyList()
        val prior = dao.candidates(session, detail.awemeId)
        val chosen = prior.firstOrNull { it.state == "CONFIRMED" }
        return local.filter { file ->
            (chosen == null || chosen.groupKey == file.logicalPath) &&
                prior.none { it.groupKey == file.logicalPath && it.state == "EXCLUDED" } &&
                (detail.durationMs <= 0 || durations.fits(file, detail))
        }
    }

    /** 只检查本批已经提交的快照，避免后页的同名作品在前页提交后才被发现。 */
    fun batchClaims(pages: List<LoadedRecoveryPage>): Map<String, List<RecoveryDetail>> {
        val scope = repo.scope()
        val details = pages.asSequence().filter { it.scope == scope && repo.withinRecoveryWindow(it.loadedAt) }
            .flatMap { it.items.asSequence().filterNotNull() }.distinctBy { it.awemeId }
        return buildMap<String, MutableList<RecoveryDetail>> {
            for (detail in details) for (video in index.videos(detail)) {
                getOrPut(video.logicalPath) { mutableListOf() }.add(detail)
            }
        }
    }

    suspend fun process(page: LoadedRecoveryPage, guard: () -> Unit,
                        claims: Map<String, List<RecoveryDetail>> = batchClaims(listOf(page)),
                        contestedPaths: Set<String> = emptySet(),
                        progress: suspend (Int, Boolean) -> Unit): RecoveryPageTotals {
        val details = page.items
        val job = currentCoroutineContext()
        val verify = {
            job.ensureActive()
            guard()
            check(repo.access.authorizationRevision == grantRevision) { "目录授权已变化，请重新扫描" }
            check(page.scope.isNotEmpty() && page.scope == repo.scope()) { "登录状态已变化，请关闭恢复模式后重新加载列表" }
            check(repo.withinRecoveryWindow(page.loadedAt)) { "分页数据已过期，请关闭恢复模式后重新加载列表" }
        }
        verify()
        val seen = hashSetOf<String>()
        val ready = mutableListOf<RecoveryCandidate>()
        var totals = RecoveryPageTotals()
        repo.exclusive {
            checkIndexCurrent()
            repo.completeSession(session)
            repo.gated(session) {
                val existing = updateExisting(page, verify)
                totals = totals.copy(updated = existing.second)
                val manualPaths = dao.localAuthorPaths().toHashSet()
                var claimedPaths: Set<String>? = null
                for ((i, detail) in details.withIndex()) {
                    verify()
                    val candidates = detail?.let(index::videos).orEmpty()
                    totals = when {
                        detail == null || !seen.add(detail.awemeId) -> totals.copy(skipped = totals.skipped + 1)
                        detail.awemeId in existing.first -> totals.copy(existing = totals.existing + 1)
                        candidates.isNotEmpty() && candidates.all { it.logicalPath in manualPaths } ->
                            totals.copy(skipped = totals.skipped + 1)
                        else -> {
                            val claimed = if (candidates.isEmpty()) emptySet() else
                                claimedPaths ?: repo.writer.claimedPaths().also { claimedPaths = it }
                            val available = candidates.filterNot { it.logicalPath in manualPaths }
                            val manualConflict = candidates.any { it.logicalPath in manualPaths && durations.fits(it, detail) }
                            val rows = stage(detail, available, claims, claimed, page, contestedPaths, manualConflict)
                            val pick = rows.singleOrNull()
                            when {
                                pick?.state == "READY" && candidates.isNotEmpty() -> { ready += pick; totals }
                                pick?.state == "CONFIRMED" -> totals.copy(confirmed = totals.confirmed + 1)
                                rows.any { it.state in setOf("REVIEW", "STALE") } -> totals.copy(review = totals.review + 1)
                                rows.isEmpty() || rows.all { it.state == "REMOTE_ONLY" } -> totals.copy(unmatched = totals.unmatched + 1)
                                else -> totals.copy(skipped = totals.skipped + 1)
                            }
                        }
                    }
                    progress(i + 1, false)
                }
            }
        }
        if (ready.isEmpty()) return totals
        verify()
        progress(details.size, true)
        return writePage(ready, totals, verify)
    }

    private suspend fun writePage(ready: List<RecoveryCandidate>, staged: RecoveryPageTotals, verify: () -> Unit): RecoveryPageTotals {
        var totals = staged
        var pending = ready
        while (pending.isNotEmpty()) {
            val preview = repo.writer.preview(pending, verify)
            totals = totals.copy(review = totals.review + pending.size - preview.rows.size)
            if (preview.rows.isEmpty()) break
            var retryIds = emptySet<String>()
            try {
                repo.writer.commit(preview, verify)
            } catch (e: RecoveryFileChanged) {
                // 文件也可能在备份期间被移走。原批次已回滚，只为剩余条目重新校验和备份。
                val items = preview.parts.flatMap { dao.items(it) }
                if (items.none { it.state == "STALE" }) throw e
                totals = totals.copy(review = totals.review + items.count { it.state == "STALE" })
                retryIds = items.filter { it.state == "PENDING" }.mapTo(hashSetOf()) { it.awemeId }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val count = totals.added + preview.parts.sumOf { dao.batch(it)?.inserted ?: 0 }
                throw IllegalStateException("已新增 ${count} 条，其余可重试。 ${e.message.orEmpty()}", e)
            }
            val batches = preview.parts.map { checkNotNull(dao.batch(it)) }
            totals = totals.copy(added = totals.added + batches.sumOf { it.inserted }, existing = totals.existing + batches.sumOf { it.skipped })
            pending = pending.filter { it.awemeId in retryIds }
        }
        return totals
    }

    /** 仅补全本账号恢复的行，在事务内读改，保留用户此后写入的操作。 */
    private suspend fun updateExisting(page: LoadedRecoveryPage, verify: () -> Unit): Pair<Set<String>, Int> {
        val details = page.items.filterNotNull().associateBy { it.awemeId }
        val existing = hashSetOf<String>()
        var updated = 0
        val downloads = repo.db.downloadedVideoDao()
        repo.db.withTransaction {
            val authors = details.values.filter { it.author.isNotBlank() && it.authorId.isNotBlank() }
                .map { RecoveryAuthor(it.author.trim(), it.authorId.trim()) }.distinct()
            dao.rememberAuthors(authors)
            for (ids in details.keys.chunked(500)) {
                for (row in downloads.getByAwemeIds(ids)) {
                    existing += row.awemeId
                    if (!row.hasUnknownHistory || dao.restoredAccountScope(row.id) != page.scope) continue
                    val detail = details.getValue(row.awemeId)
                    val metadata = row.copy(
                        userName = row.userName.ifBlank { detail.author },
                        videoAuthorSecUserId = row.videoAuthorSecUserId.ifBlank { detail.authorId },
                        desc = row.desc.ifBlank { detail.description },
                        createTime = if (row.createTime > 0) row.createTime else detail.createTime,
                        diggCount = if (row.diggCount > 0) row.diggCount else detail.diggCount,
                        collectCount = if (row.collectCount > 0) row.collectCount else detail.collectCount,
                    )
                    val enriched = page.relations.getValue(row.awemeId).applyTo(metadata)
                    if (enriched == row) continue
                    downloads.update(enriched)
                    updated++
                }
            }
            verify()
        }
        if (updated > 0) repo.notifyDownloadsChanged()
        return existing to updated
    }

    private suspend fun stage(detail: RecoveryDetail, candidates: List<RecoveryFile>,
                              claims: Map<String, List<RecoveryDetail>>, claimed: Set<String>, page: LoadedRecoveryPage,
                              contestedPaths: Set<String>, manualConflict: Boolean): List<RecoveryCandidate> {
        val id = detail.awemeId
        val prior = dao.candidates(session, id)
        val terminal = prior.filter { it.state == "APPLIED" || it.state == "ALREADY_PRESENT" }
        if (terminal.isNotEmpty()) return terminal
        if (candidates.isEmpty() && prior.isEmpty()) return emptyList()
        val json = repo.gson.toJson(detail)
        val previous = dao.work(session, id)
        val relation = page.relations[id]
        val saved = previous?.takeIf { it.authScopeHash == page.scope }?.relationJson
        val merged = relation?.let { next ->
            saved?.let { repo.gson.fromJson(it, RecoveryRelation::class.java).merge(next) } ?: next
        }
        val work = (previous ?: RecoveryWork(session, id)).copy(state = "SUCCESS",
            relationJson = merged?.let(repo.gson::toJson) ?: saved,
            detailJson = json, detailHash = sha256(json), fetchedAt = page.loadedAt, authScopeHash = page.scope)
        val confirmed = prior.singleOrNull { it.state == "CONFIRMED" }
        if (confirmed != null) return listOf(refreshConfirmed(confirmed, checkNotNull(previous), work, detail))
        val manualStale = prior.filter { it.state == "STALE" && it.confirmedAt > 0 }
        if (manualStale.isNotEmpty()) {
            dao.update(work)
            return manualStale
        }

        val excluded = prior.filter { it.state == "EXCLUDED" }
        val excludedPaths = excluded.mapTo(hashSetOf()) { it.groupKey }
        val eligible = candidates.filterNot { it.logicalPath in excludedPaths }
        val missing = eligible.filterTo(hashSetOf()) { durations.duration(it) == null }
        val fitting = eligible.filter { it !in missing && durations.fits(it, detail) }
        val free = fitting.filterNot { it.referenced || it.logicalPath in claimed }
        val videos = free.ifEmpty { fitting.ifEmpty { eligible } }
        if (candidates.isEmpty()) {
            val reason = "本次列表资料未匹配原候选文件名，请核对所选文件"
            return repo.db.withTransaction {
                dao.update(work)
                prior.map { row ->
                    if (!row.method.startsWith("列表 · ") || row.state !in setOf("READY","REVIEW","STALE") ||
                        row.reason == reason) return@map row
                    check(dao.review(session, id, row.groupKey, row.revision, "REVIEW", "", 0, reason = reason) == 1)
                    row.copy(state = "REVIEW", reason = reason, fingerprint = "", revision = row.revision + 1)
                }
            }
        }
        val choices = mutableListOf<RecoveryCandidate>()
        for (video in videos) {
            val path = video.logicalPath
            val covers = index.covers(video)
            val available = covers.filter { !it.referenced && it.logicalPath !in claimed && (it.awemeId == null || it.awemeId == id) &&
                repo.access.readableCover(it.logicalPath) }
            val cover = available.singleOrNull()?.takeIf { covers.size == 1 }
            val inputs = RecoveryInputs(path, listOf(path), cover?.logicalPath,
                coverOptions = available.map { it.logicalPath })
            val reason = when {
                video in missing -> MissingRecoveryMedia(path).message
                manualConflict -> "已有按作者恢复的同名视频时长也吻合，请核对作品归属"
                videos.size != 1 -> "同名视频无法由时长唯一确定，请预览并选择主文件"
                video.referenced || path in claimed -> "本地视频已有记录引用"
                detail.author.isBlank() || detail.authorId.isBlank() || detail.createTime <= 0 -> "列表返回的作品信息不完整"
                !durations.fits(video,detail) -> "时长缺失或与本地视频不符"
                path in contestedPaths || claims[path].orEmpty().any { other ->
                    other.awemeId != id && durations.fits(video, other) &&
                        repo.db.downloadedVideoDao().getByAwemeId(other.awemeId) == null &&
                        dao.candidates(session, other.awemeId).none {
                            it.state == "CONFIRMED" && it.groupKey != path || it.state == "EXCLUDED" && it.groupKey == path
                        }
                } ||
                    repo.hasCompetingVideo(session, video, id, durations) ||
                    hasUnresolvedHint(page, video, id, claims[path].orEmpty()) -> "多个作品指向同一个本地文件"
                covers.isNotEmpty() && cover == null -> {
                    val absent = covers.singleOrNull()?.takeIf { repo.access.definitelyMissing(it.logicalPath) }
                    if (absent == null) "同名封面有多个、不可读或已占用，请核对"
                    else MissingRecoveryMedia(absent.logicalPath).message
                }
                video.awemeId == id -> null
                cover == null -> "旧文件名吻合，缺少完整同名的本地封面"
                else -> null
            }
            val method = if (video.awemeId == id) "文件名 ID" else "历史文件名与同名封面"
            choices += RecoveryCandidate(session, id, path, repo.gson.toJson(inputs),
                "列表 · ${page.source} · $method", reason ?: "视频与列表作品一致", if (reason == null) "READY" else "REVIEW",
                revision = UUID.randomUUID().mostSignificantBits)
        }
        val rows = choices.map { candidate ->
            if (candidate.state != "READY") candidate else try {
                candidate.copy(fingerprint = repo.fingerprint(candidate, work, verifyScan = true))
            } catch (e: RecoveryFileChanged) {
                candidate.copy(state = "STALE", reason = e.message.orEmpty())
            }
        }
        repo.db.withTransaction {
            dao.insertWorks(listOf(work))
            dao.update(work)
            dao.resetListSuggestions(session, id)
            rows.forEach { row -> dao.insert(row) }
        }
        return rows.ifEmpty { excluded }
    }

    /** 作者页只出现一条时，仍需考虑旧索引里命中同一路径的其他作品。 */
    private suspend fun hasUnresolvedHint(page: LoadedRecoveryPage, video: RecoveryFile, id: String,
                                          observed: List<RecoveryDetail>): Boolean {
        val others = repo.db.likedRecoveryDao().claimants("$session:${page.scope}", video.logicalPath)
        return others.any { other ->
            if (other == id) return@any false
            val prior = dao.candidates(session, other)
            if (prior.any { it.state == "EXCLUDED" && it.groupKey == video.logicalPath ||
                    it.state == "CONFIRMED" && it.groupKey != video.logicalPath }) return@any false
            val detail = observed.firstOrNull { it.awemeId == other } ?: dao.work(session, other)
                ?.takeIf { it.authScopeHash == page.scope }?.detailJson?.let { repo.gson.fromJson(it, RecoveryDetail::class.java) }
            detail == null || detail.durationMs <= 0 || durations.fits(video, detail)
        }
    }

    private suspend fun refreshConfirmed(candidate: RecoveryCandidate, previous: RecoveryWork,
                                         observed: RecoveryWork, detail: RecoveryDetail): RecoveryCandidate {
        val before = previous.detailJson?.let { repo.gson.fromJson(it, RecoveryDetail::class.java) }
        val inputs = repo.gson.fromJson(candidate.inputsJson, RecoveryInputs::class.java)
        val reason = when {
            previous.authScopeHash != observed.authScopeHash -> "确认时的登录账号已变化，请重新确认"
            previous.state != "SUCCESS" || before?.copy(diggCount = detail.diggCount, collectCount = detail.collectCount) != detail ->
                "作品资料已变化，请重新核对所选文件"
            inputs.cover != inputs.exactVideoCoverOptions().cover -> "所选视频与封面文件名不一致，请重新选择封面"
            else -> null
        }
        if (reason == null) {
            // 确认指纹和已预览的清单采用当时的元数据。新页证明此账号仍能取得相同作品。
            dao.update(previous.copy(fetchedAt = maxOf(previous.fetchedAt, observed.fetchedAt), relationJson = observed.relationJson))
            return candidate
        }
        return repo.db.withTransaction {
            dao.update(observed)
            check(dao.review(session, candidate.awemeId, candidate.groupKey, candidate.revision,
                "STALE", "", candidate.confirmedAt, reason = reason) == 1)
            candidate.copy(state = "STALE", revision = candidate.revision + 1, fingerprint = "", reason = reason)
        }
    }
}
