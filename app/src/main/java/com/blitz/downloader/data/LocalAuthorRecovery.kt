package com.blitz.downloader.data

import androidx.room.withTransaction
import com.blitz.downloader.data.db.RecoveryAuthor
import com.blitz.downloader.data.db.RecoveryAuthorAlias
import com.blitz.downloader.data.db.RecoveryCandidate
import com.blitz.downloader.data.db.RecoveryWork
import com.blitz.downloader.download.BatchDownloadCoordinator
import com.blitz.downloader.model.RecoveryDetail
import com.blitz.downloader.model.RecoveryInputs
import com.blitz.downloader.model.RecoveryNames
import com.blitz.downloader.model.sha256
import kotlinx.coroutines.flow.first
import java.util.UUID

data class LocalAuthorVideo(val path: String, val cover: String?, val title: String, val durationMs: Long)

data class LocalAuthorPlan(
    val session: String, val author: String, val authorId: String, val grant: Long,
    val videos: List<LocalAuthorVideo>, val skipped: Int, val displayAuthor: String = author,
)

internal const val LOCAL_FILE_STATE = "LOCAL_FILE"
internal const val LOCAL_FILE_PREFIX = "local-file-"
internal fun localFileId(path: String) = LOCAL_FILE_PREFIX + sha256(RecoveryNames.logical(path))

/** 仅从用户正在查看的未匹配作者分组准备清单。预览不创建作品、候选或下载行。 */
internal class LocalAuthorRecovery(private val repo: MediaRecoveryRepository) {
    private val dao = repo.dao

    suspend fun setAlias(session: String, author: String, expected: RecoveryAuthorAlias?, target: RecoveryAuthor?) = repo.exclusive {
        require(author.isNotBlank())
        val prefix = BatchDownloadCoordinator.fileNameAuthor(author)
        repo.db.withTransaction {
            repo.completeSession(session)
            val previous = dao.authorAliases().first().find { it.fileAuthor == prefix }
            check(previous == expected) { "作者关联已变化，请重新查看" }
            if (target != null) check(target in dao.authorDirectory().first()) {
                "库内作者已变化，请重新选择"
            }
            val next = target?.let { RecoveryAuthorAlias(prefix, it.nickname, it.secUserId) }
            if (next == previous) return@withTransaction
            val ranked = rankUnmatched(dao.unboundPaths(session).first(), dao.remoteOnly(session).first(),
                dao.knownNicknames().first(), repo.gson)
            val paths = ranked.filter { it.entry.author == author && it.entry.file?.kind == "VIDEO" }
                .map { it.entry.file!!.logicalPath }
            check(paths.isNotEmpty()) { "此作者已没有未匹配视频" }
            if (next == null) dao.removeAlias(prefix) else dao.saveAlias(next)
            paths.chunked(400).forEach { dao.clearUnreviewedSuggestions(session, it) }
            val affectedIds = listOfNotNull(previous?.secUserId, next?.secUserId).filter(String::isNotBlank)
            dao.revisitAuthors(affectedIds, author)
        }
    }

    suspend fun plan(session: String, author: String): LocalAuthorPlan {
        require(author.isNotBlank())
        repo.completeSession(session)
        val grant = repo.access.authorizationRevision
        val known = dao.knownNicknames().first()
        val ranked = rankUnmatched(dao.unboundPaths(session).first(), dao.remoteOnly(session).first(), known, repo.gson)
        val paths = ranked.filter { it.entry.author == author && it.entry.file?.kind == "VIDEO" }
            .map { it.entry.file!!.logicalPath }
        val files = dao.files(session).associateBy { it.logicalPath }
        val covers = files.values.filter { it.kind == "COVER" }.groupBy { RecoveryNames.exactStem(it.logicalPath) }
        val videoCounts = files.values.filter { it.kind == "VIDEO" }.groupingBy { RecoveryNames.exactStem(it.logicalPath) }.eachCount()
        val claimed = repo.writer.claimedPaths()
        val fileAuthor = BatchDownloadCoordinator.fileNameAuthor(author)
        val identity = resolveAuthor(session, author, known)
        val videos = paths.mapNotNull { path ->
            val file = files[path] ?: return@mapNotNull null
            val parsed = RecoveryNames.parse("videos", path.substringAfterLast('/')) ?: return@mapNotNull null
            val id = localFileId(path)
            if (file.referenced || file.awemeId != null || parsed.work != null || path in claimed ||
                dao.competingCandidates(session, path, id).isNotEmpty() ||
                dao.candidates(session,id).any { it.state in setOf("EXCLUDED", "APPLIED", "ALREADY_PRESENT") } ||
                repo.db.downloadedVideoDao().getByAwemeId(id) != null) return@mapNotNull null
            val stem = RecoveryNames.exactStem(path)
            val metadata = try { repo.access.videoMetadata(path) } catch (_: java.io.IOException) { null }
                ?: return@mapNotNull null
            val cover = covers[stem]?.singleOrNull()?.takeIf { videoCounts[stem] == 1 && !it.referenced && it.awemeId == null &&
                it.logicalPath !in claimed && repo.access.readableCover(it.logicalPath) }
            LocalAuthorVideo(path, cover?.logicalPath, stem.removePrefix("${fileAuthor}_"), metadata.durationMs)
        }
        return LocalAuthorPlan(session, author, identity.secUserId, grant, videos, paths.size - videos.size, identity.nickname)
    }

    suspend fun resolveAuthor(session: String, author: String, known: List<String>): RecoveryAuthor {
        if (author.isBlank()) return RecoveryAuthor("", "")
        val prefix = BatchDownloadCoordinator.fileNameAuthor(author)
        dao.authorAliases().first().find { it.fileAuthor == prefix }?.let { return RecoveryAuthor(it.nickname, it.secUserId) }
        if (known.any { it != author && BatchDownloadCoordinator.fileNameAuthor(it) == prefix }) return RecoveryAuthor(author, "")
        val ids = dao.localAuthorIds(author).toMutableSet()
        dao.works(session).asSequence().filter { it.state == "SUCCESS" }.mapNotNull { it.detailJson }
            .map { repo.gson.fromJson(it, RecoveryDetail::class.java) }
            .filter { it.author == author && it.authorId.isNotBlank() }.forEach { ids += it.authorId }
        return RecoveryAuthor(author, ids.singleOrNull().orEmpty())
    }

    /** 只有确认按钮调用此入口。保留原预览范围，拒绝悄悄加入后来出现的文件。 */
    suspend fun prepareConfirmed(plan: LocalAuthorPlan): RecoveryPreview {
        require(plan.videos.isNotEmpty())
        val selected = repo.exclusive {
            val current = plan(plan.session, plan.author)
            check(current == plan) { "待恢复文件或作者信息已变化，请重新查看该作者" }
            val media = plan.videos.map { video ->
                val id = localFileId(video.path)
                val detail = RecoveryDetail(id, "video", plan.displayAuthor, plan.authorId, video.title, 0, video.durationMs, 0, 0)
                val input = RecoveryInputs(video.path, listOf(video.path), video.cover)
                detail to input
            }
            repo.confirmLocalMedia(plan.session, media)
        }
        return repo.writer.preview(selected)
    }
}

/** 将已核对的本地作品冻结为候选，复用恢复服务的备份、写回和中断处理。 */
internal suspend fun MediaRecoveryRepository.confirmLocalMedia(
    session: String, media: List<Pair<RecoveryDetail, RecoveryInputs>>,
): List<RecoveryCandidate> {
    val now = System.currentTimeMillis()
    val pairs = media.map { (detail, input) ->
        val json = gson.toJson(detail)
        val work = RecoveryWork(session, detail.awemeId, state = LOCAL_FILE_STATE, detailJson = json, detailHash = sha256(json))
        val candidate = RecoveryCandidate(session, detail.awemeId, input.main, gson.toJson(input), "本地文件",
            "用户已确认本地文件", "CONFIRMED", UUID.randomUUID().mostSignificantBits, confirmedAt = now)
        work to candidate.copy(fingerprint = fingerprint(candidate, work, verifyScan = true))
    }
    db.withTransaction {
        for ((work, candidate) in pairs) {
            dao.insertWorks(listOf(work))
            dao.update(work)
            dao.resetCandidates(session, work.awemeId)
            dao.insert(candidate)
        }
    }
    return pairs.map { it.second }
}
