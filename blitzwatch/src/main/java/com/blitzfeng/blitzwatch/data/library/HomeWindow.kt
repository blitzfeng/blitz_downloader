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

internal class HomeWindow(val total: Int, val position: Int, val start: Int, val videos: List<HomeVideo>) {
    operator fun get(index: Int) = videos.getOrNull(index - start)
}

private suspend fun <T> WatchDatabase.readRevision(
    revision: HomeRevision, query: VideoQuery, read: suspend LibraryDao.(VideoSql) -> T,
): T? = withTransaction {
    val dao = library()
    val row = dao.find(revision.scope)
    if (row?.revision != revision || row.successMs <= 0 || dao.availableCount(row.localId) != revision.total) {
        return@withTransaction null
    }
    dao.read(VideoSql(row.localId, query))
}

internal suspend fun WatchDatabase.orderedIds(revision: HomeRevision, query: VideoQuery) =
    readRevision(revision, query) { queryStrings(it.ids()) }

internal data class Film(
    val asset: Asset, val title: String, val author: String, val tags: List<String>, val publishedAtSec: Long?,
)

internal suspend fun WatchDatabase.film(revision: HomeRevision, videoId: String): Film? = withTransaction {
    val dao = library()
    val id = revision.localId
    if (dao.find(revision.scope)?.revision != revision) return@withTransaction null
    val video = dao.video(id, videoId) ?: return@withTransaction null
    val asset = dao.resources(id, videoId).singleOrNull { it.role == "video" } ?: return@withTransaction null
    Film(asset, video.title, dao.authorName(id, video.authorKey).orEmpty(), dao.tagNames(id, videoId), video.publishedAtSec)
}

internal suspend fun WatchDatabase.suggestions(revision: HomeRevision, query: VideoQuery) =
    readRevision(revision, query.copy(keyword = "")) { sql ->
        queryStrings(sql.suggestions()).asSequence().map { it.trim() }.filter { it.isNotEmpty() }
            .distinct().take(6).toList()
    }

internal suspend fun WatchDatabase.preview(revision: HomeRevision, query: VideoQuery) =
    readRevision(revision, query) { count(it.count()) }

internal suspend fun WatchDatabase.candidates(revision: HomeRevision, query: VideoQuery, facet: Facet) =
    readRevision(revision, query.without(facet)) { candidates(it.candidates(facet)) }

// 每次只读取锚点所在页和相邻两页。数量、排名与卡片共用同一事务快照。
internal suspend fun WatchDatabase.window(
    revision: HomeRevision, index: Int, anchor: String? = null, query: VideoQuery = VideoQuery(),
) = readRevision(revision, query) { sql ->
    val total = count(sql.count())
    val position = (anchor?.let { rank(sql.rank(it)) } ?: index).coerceIn(0, maxOf(0, total - 1))
    val page = position / HOME_PAGE_SIZE
    val start = maxOf(0, page - 1) * HOME_PAGE_SIZE
    val end = minOf(total, (page + 2) * HOME_PAGE_SIZE)
    HomeWindow(total, position, start, homePage(sql.cards(start, end - start)))
}
