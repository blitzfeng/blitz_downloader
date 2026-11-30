package com.blitz.downloader.data

import androidx.room.withTransaction
import com.blitz.downloader.data.db.RecoveryCandidate
import com.blitz.downloader.data.db.RecoveryFile
import com.blitz.downloader.model.RecoveryInputs
import com.blitz.downloader.model.RecoveryNames
import java.io.IOException

internal sealed interface UnmatchedDeletion {
    val session: String

    data class Local(val file: RecoveryFile, val digest: String?, val grant: Long) : UnmatchedDeletion {
        override val session get() = file.sessionId
    }

    data class Remote(val candidate: RecoveryCandidate) : UnmatchedDeletion {
        override val session get() = candidate.sessionId
    }
}

internal suspend fun MediaRecoveryRepository.previewFileDeletion(session: String, path: String) = exclusive {
    completeSession(session)
    val file = requireNotNull(dao.file(session, path)) { "文件已移出扫描清单" }
    deletableSuggestions(file)
    UnmatchedDeletion.Local(file, deletionDigest(file), access.authorizationRevision)
}

/** 先核对扫描时的文件，再固定预览时的完整内容，防止确认期间同路径被另一文件替换。 */
private suspend fun MediaRecoveryRepository.deletionDigest(file: RecoveryFile): String? {
    val path = file.logicalPath
    try {
        check(access.metadata(path) == (file.size to file.modified) &&
            quickHash(access, path, file.size, file.modified) == file.quickHash) {
            "文件与扫描时不同，请重新扫描后核对"
        }
        return fullHash(access, path).also {
            check(file.fullSha256 == null || it == file.fullSha256) { "文件内容已变化，请重新扫描" }
        }
    } catch (e: IOException) {
        if (access.definitelyMissing(path)) return null
        throw e
    }
}

private suspend fun MediaRecoveryRepository.deletableSuggestions(file: RecoveryFile): List<RecoveryCandidate> {
    val path = file.logicalPath
    check(file.kind in setOf("VIDEO", "IMAGE") && !file.referenced && file.awemeId == null) { "文件已有关联" }
    val folder = path.substringBeforeLast('/').removePrefix(RecoveryNames.root + "/")
    val parsed = requireNotNull(RecoveryNames.parse(folder, path.substringAfterLast('/'))) { "文件路径无效" }
    check(path.startsWith(RecoveryNames.root + "/") && parsed.kind == file.kind && parsed.work == null) {
        "文件不属于可删除的未匹配媒体"
    }
    check(path !in writer.claimedPaths()) { "库内下载记录正在使用此文件" }
    if (file.kind == "IMAGE") {
        val albumUsed = db.downloadedVideoDao().getAllByMediaType("image").any {
            RecoveryNames.parse("images", it.filePath.substringAfterLast('/'))?.group == parsed.group
        }
        check(!albumUsed) { "此图片属于已入库图集" }
    }
    return dao.fileCandidates(file.sessionId).filter { row ->
        row.groupKey == path || gson.fromJson(row.inputsJson, RecoveryInputs::class.java).let {
            path in it.members || path == it.cover || path in it.evidence.orEmpty()
        }
    }.also { rows ->
        check(rows.all { it.state in setOf("READY", "REVIEW", "STALE") && it.confirmedAt == 0L }) {
            "已确认的恢复记录正在使用此文件，请先核对关联"
        }
    }
}

internal suspend fun MediaRecoveryRepository.deleteUnmatched(plan: UnmatchedDeletion): Unit = exclusive {
    completeSession(plan.session)
    when (plan) {
        is UnmatchedDeletion.Remote -> db.withTransaction {
            val c = plan.candidate
            check(dao.unmatchedRemote(c.sessionId, c.awemeId) == c) { "作品已有关联或记录已变化，请刷新后重试" }
            check(dao.deleteCandidate(c) == 1)
            dao.deleteWorkWithoutCandidates(c.sessionId, c.awemeId)
        }
        is UnmatchedDeletion.Local -> {
            val file = plan.file
            val path = file.logicalPath
            check(plan.grant == access.authorizationRevision && deletionDigest(file) == plan.digest) {
                "文件或目录授权已变化，请重新核对"
            }
            db.withTransaction {
                check(dao.file(plan.session, path) == file) { "扫描记录已变化，请重新核对" }
                deletableSuggestions(file).forEach { check(dao.deleteCandidate(it) == 1) }
                check(dao.deleteUnboundFile(plan.session, path) == 1) { "该文件已经关联" }
                // 文件操作失败时 Room 回滚。若在删除后中断，重试可核实文件缺失并清理扫描行。
                if (plan.digest == null) {
                    check(access.definitelyMissing(path)) { "无法确认文件已缺失，请重新核对" }
                } else {
                    check(access.metadata(path) == (file.size to file.modified)) { "文件已变化，请重新核对" }
                    access.deleteUnmatchedFile(path)
                }
            }
        }
    }
}
