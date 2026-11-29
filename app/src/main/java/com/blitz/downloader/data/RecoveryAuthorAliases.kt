package com.blitz.downloader.data

import com.blitz.downloader.data.db.MediaRecoveryDao
import com.blitz.downloader.data.db.RecoveryAuthorAlias
import com.blitz.downloader.download.BatchDownloadCoordinator.fileNameAuthor
import com.blitz.downloader.model.RecoveryDetail
import com.blitz.downloader.model.RecoveryNames
import kotlinx.coroutines.flow.first

/** 按已知作者的最长完整前缀判断归属，支持旧昵称本身带下划线。 */
internal class RecoveryAuthorAliases(
    val rows: List<RecoveryAuthorAlias> = emptyList(), knownNames: List<String> = emptyList(),
) {
    private val byPrefix = rows.associateBy { it.fileAuthor }
    private val byId = rows.filter { it.secUserId.isNotBlank() }.groupBy { it.secUserId }
    private val prefixes = if (rows.isEmpty()) emptySet() else knownNames.mapTo(byPrefix.keys.toMutableSet(), ::fileNameAuthor)

    fun names(detail: RecoveryDetail): Set<String> = buildSet {
        add(detail.author)
        byId[detail.authorId].orEmpty().forEach { add(it.fileAuthor) }
    }

    fun accepts(path: String, detail: RecoveryDetail, matchedName: String? = null): Boolean {
        if (rows.isEmpty()) return true
        val stem = RecoveryNames.exactStem(path)
        val current = fileNameAuthor(detail.author)
        var end = stem.lastIndexOf('_')
        while (end >= 0) {
            val prefix = stem.substring(0, end)
            val alias = byPrefix[prefix]
            if (alias != null) return alias.secUserId.isNotBlank() && alias.secUserId == detail.authorId
            if (prefix == current || prefix in prefixes) {
                return matchedName == null || fileNameAuthor(matchedName) !in byPrefix || prefix == fileNameAuthor(matchedName)
            }
            end = stem.lastIndexOf('_', end - 1)
        }
        return true
    }
}

internal suspend fun MediaRecoveryDao.loadAuthorAliases(): RecoveryAuthorAliases {
    val aliases = authorAliases().first()
    return RecoveryAuthorAliases(aliases, if (aliases.isEmpty()) emptyList() else knownNicknames().first())
}
