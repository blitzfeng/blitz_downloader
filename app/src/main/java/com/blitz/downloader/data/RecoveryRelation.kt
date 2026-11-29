package com.blitz.downloader.data

import com.blitz.downloader.config.AppConfig
import com.blitz.downloader.data.db.DownloadedVideoEntity

/** 收藏夹上下文随分页冻结，夹名缺失时仍可确认收藏关系。 */
internal data class RecoveryListSource(
    val type: String = DownloadSourceType.RECOVERED,
    val folderId: String = "",
    val folderName: String = "",
) {
    fun relation(userDigged: Int, collectStat: Int): RecoveryRelation {
        val folder = type == DownloadSourceType.COLLECTS
        val name = if (folder && folderName != folderId) folderName else ""
        return RecoveryRelation(type, if (folder) folderId else "", name,
            DownloadedVideoRepository.listUserRelation(type, userDigged, collectStat, name))
    }
}

/** 单个来源字段保留最具体的已知列表，关系字段可以同时显示喜欢和多个已观察到的收藏夹。 */
internal data class RecoveryRelation(
    val type: String, val folderId: String, val folderName: String, val labels: String,
) {
    fun merge(next: RecoveryRelation): RecoveryRelation {
        val sameFolder = type == DownloadSourceType.COLLECTS && folderId.isNotEmpty() && folderId == next.folderId
        val primary = when {
            sameFolder && next.folderName.isNotBlank() -> next
            next.type == DownloadSourceType.COLLECTS && (type != next.type || folderId.isEmpty() ||
                folderName.isBlank() && next.folderName.isNotBlank()) -> next
            type == DownloadSourceType.POST && next.type in setOf(DownloadSourceType.LIKE, DownloadSourceType.COLLECT) -> next
            type == DownloadSourceType.RECOVERED -> next
            else -> this
        }
        val parts = labels.split('|').map(String::trim).filter(String::isNotEmpty).toMutableSet()
        if (sameFolder && next.folderName.isNotBlank() && folderName != next.folderName) parts.remove(folderName)
        parts += next.labels.split('|').map(String::trim).filter(String::isNotEmpty)
        val liked = parts.remove(DownloadSourceType.LIKE)
        if (parts.size > 1) parts.remove(DownloadSourceType.COLLECT)
        val all = if (liked) listOf(DownloadSourceType.LIKE) + parts else parts
        return primary.copy(labels = all.joinToString("|"))
    }

    fun applyTo(row: DownloadedVideoEntity): DownloadedVideoEntity {
        val merged = RecoveryRelation(row.downloadType, row.collectId, row.collectionType, row.userRelation).merge(this)
        return row.copy(downloadType = merged.type, collectId = merged.folderId,
            collectionType = merged.folderName, userRelation = merged.labels,
            sourceOwnerSecUserId = when (merged.type) {
                DownloadSourceType.POST -> row.videoAuthorSecUserId
                DownloadSourceType.RECOVERED -> row.sourceOwnerSecUserId
                else -> AppConfig.MY_SEC_USER_ID
            })
    }
}
