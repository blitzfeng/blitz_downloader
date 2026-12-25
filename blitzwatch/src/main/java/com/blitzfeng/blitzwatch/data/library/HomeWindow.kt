package com.blitzfeng.blitzwatch.data.library

import androidx.room.Embedded
import androidx.room.withTransaction
import com.blitzfeng.blitzwatch.data.connection.LibraryScope

internal data class HomeRevision(
    val scope: LibraryScope,
    val localId: String,
    val sequence: Long,
    val version: String,
    val digest: String,
    val total: Int,
)

internal val Library.revision get() = HomeRevision(scope, localId, sequence, versionId, sha256, counts.videos)

internal data class Cover(val path: String, val sha256: String, val size: Long)

internal data class HomeVideo(
    val videoId: String,
    val author: String,
    val description: String,
    val publishedAtSec: Long?,
    @Embedded(prefix = "cover_") val cover: Cover?,
)

internal const val HOME_PAGE_SIZE = 48

internal class HomeWindow(val position: Int, val start: Int, val videos: List<HomeVideo>) {
    operator fun get(index: Int) = videos.getOrNull(index - start)
}

// 每次只读取锚点所在页和相邻两页。数量、排名与卡片共用同一事务快照。
internal suspend fun WatchDatabase.window(revision: HomeRevision, index: Int, anchor: String? = null) =
    withTransaction {
        val dao = library()
        val id = revision.localId
        if (dao.find(revision.scope)?.revision != revision || dao.availableCount(id) != revision.total) {
            return@withTransaction null
        }
        val position = (anchor?.let { dao.rank(id, it) } ?: index).coerceIn(0, maxOf(0, revision.total - 1))
        val page = position / HOME_PAGE_SIZE
        val start = maxOf(0, page - 1) * HOME_PAGE_SIZE
        val end = minOf(revision.total, (page + 2) * HOME_PAGE_SIZE)
        HomeWindow(position, start, dao.homePage(id, start, end - start))
    }
