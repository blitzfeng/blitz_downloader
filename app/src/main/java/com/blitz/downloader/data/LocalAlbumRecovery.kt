package com.blitz.downloader.data

import com.blitz.downloader.data.db.RecoveryAuthor
import com.blitz.downloader.data.db.RecoveryFile
import com.blitz.downloader.download.BatchDownloadCoordinator
import com.blitz.downloader.model.RecoveryDetail
import com.blitz.downloader.model.RecoveryInputs
import com.blitz.downloader.model.RecoveryNames
import kotlinx.coroutines.flow.first

data class LocalAlbumPlan(
    val session: String, val author: RecoveryAuthor, val title: String, val inputs: RecoveryInputs, val grant: Long,
)

/** 从组内任意图片进入，序号最小的静态图作为主图和封面。 */
internal suspend fun MediaRecoveryRepository.planLocalAlbum(session: String, path: String): LocalAlbumPlan {
    completeSession(session)
    val file = requireNotNull(dao.file(session, path)) { "图片已移出扫描清单" }
    require(file.kind == "IMAGE") { "请选择未匹配的图片" }
    val inputs = localAlbumInputs(file)
    check(path in inputs.members)
    val known = dao.knownNicknames().first()
    val name = authorFromStem(file.groupKey, fileAuthorNames(known.asSequence()))
    val author = localAuthor.resolveAuthor(session, name, known)
    val title = if (name.isEmpty()) file.groupKey else file.groupKey.removePrefix(BatchDownloadCoordinator.fileNameAuthor(name) + "_")
    return LocalAlbumPlan(session, author, title, inputs, access.authorizationRevision)
}

internal suspend fun MediaRecoveryRepository.localAlbumInputs(file: RecoveryFile): RecoveryInputs {
    val files = dao.albumFiles(file.sessionId, file.groupKey)
    val stills = files.filter { it.kind == "IMAGE" }
    val main = checkNotNull(stills.firstOrNull()) { "此组已没有图片" }.logicalPath
    val liveNames = stills.mapTo(hashSetOf()) { it.logicalPath.substringBeforeLast('.').lowercase() }
    val members = files.filter { it.kind == "IMAGE" || it.logicalPath.substringBeforeLast('.').lowercase() in liveNames }
    val paths = members.map { it.logicalPath }
    val id = localFileId(main)
    val claimed = writer.claimedPaths()
    check(members.all { !it.referenced && it.awemeId == null && it.logicalPath !in claimed }) { "图集中有文件已关联其他作品，请重新扫描核对" }
    check(db.downloadedVideoDao().getAllByMediaType("image").none {
        RecoveryNames.parse("images", it.filePath.substringAfterLast('/'))?.group == file.groupKey
    }) { "此图集已经入库" }
    val pathSet = paths.toSet()
    check(dao.fileCandidates(file.sessionId).none { candidate ->
        candidate.awemeId != id && gson.fromJson(candidate.inputsJson, RecoveryInputs::class.java).let { other ->
            candidate.groupKey in pathSet || other.members.any(pathSet::contains) || other.cover in pathSet
        }
    }) { "图集成员已有其他恢复候选，请先核对关联" }
    return RecoveryInputs(main, paths, cover = main)
}

internal suspend fun MediaRecoveryRepository.prepareLocalAlbum(plan: LocalAlbumPlan): RecoveryPreview {
    val selected = exclusive {
        check(planLocalAlbum(plan.session, plan.inputs.main) == plan) { "图集或作者信息已变化，请重新查看" }
        val detail = RecoveryDetail(localFileId(plan.inputs.main), "image", plan.author.nickname, plan.author.secUserId,
            plan.title, 0, 0, 0, 0)
        confirmLocalMedia(plan.session, listOf(detail to plan.inputs))
    }
    return writer.preview(selected)
}
