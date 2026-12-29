package com.blitzfeng.blitzwatch.data.library

import androidx.room.withTransaction
import com.blitz.core.cloud.PublicCommit
import com.blitzfeng.blitzwatch.data.VideoCatalog
import com.blitzfeng.blitzwatch.data.connection.LibraryScope
import com.blitzfeng.blitzwatch.data.connection.shortLibraryId
import com.blitzfeng.blitzwatch.data.connection.Problem
import com.blitzfeng.blitzwatch.data.connection.fail
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class Baseline(val library: Library?, val actual: Counts?) {
    val complete get() = library != null && library.successMs > 0 && library.counts == actual

    /** 相同版本必须指向同一份原始字节。即使本地需要修复，也不能接受身份冲突。 */
    fun needsCatalog(commit: PublicCommit): Boolean {
        val previous = library ?: return true
        if (commit.libraryId != (previous.scope.shortLibraryId ?: previous.scope.libraryId) || commit.sequence < previous.sequence ||
            (commit.sequence == previous.sequence) != (commit.versionId == previous.versionId)
        ) fail(Problem.REVISION)
        if (commit.sequence > previous.sequence) return true
        if (commit.catalog.sha256 != previous.sha256 || commit.catalog.size != previous.bytes) fail(Problem.REVISION)
        return !complete
    }
}

internal suspend fun LibraryDao.baseline(scope: LibraryScope): Baseline {
    val library = find(scope)
    return Baseline(library, library?.let { counts(it.localId) })
}

internal data class Changes(
    val library: Library,
    val added: Int,
    val authors: List<Author> = emptyList(),
    val tags: List<Tag> = emptyList(),
    val videos: List<Video> = emptyList(),
    val assets: List<Asset> = emptyList(),
    val newLinks: List<VideoTag> = emptyList(),
    val oldLinks: List<VideoTag> = emptyList(),
    val oldAssets: List<Asset> = emptyList(),
)

// 网络和比较均在写事务外进行。失效作品保留原身份与最后一次资源，公开查询只包含有效作品。
internal suspend fun LibraryDao.compare(scope: LibraryScope, base: Baseline, catalog: VideoCatalog): Changes {
    val marker = catalog.commit
    if ((scope.shortLibraryId ?: scope.libraryId) != marker.libraryId) fail(Problem.REVISION)
    if (!base.needsCatalog(marker)) return Changes(requireNotNull(base.library), 0)
    return compare(scope, base, marker.sequence, marker.versionId, marker.catalog.sha256, marker.catalog.size, catalog.videos)
}

internal suspend fun LibraryDao.compare(
    scope: LibraryScope, base: Baseline, sequence: Long, version: String, digest: String, bytes: Long,
    candidates: List<com.blitzfeng.blitzwatch.data.VideoCandidate>, home: Boolean = false,
): Changes {
    val id = base.library?.localId ?: UUID.randomUUID().toString()
    val authors = mutableMapOf<String, Author>()
    val tags = mutableMapOf<String, Tag>()
    val videos = mutableListOf<Video>()
    val links = mutableSetOf<VideoTag>()
    val assets = mutableListOf<Asset>()
    val oldVideos = allVideos(id).associateByTo(HashMap()) { it.videoId }
    val oldAssets = allAssets(id).associateByTo(HashMap()) { it.videoId to it.role }
    val oldLinks = allLinks(id).toHashSet()
    var added = 0
    var linkCount = 0
    var assetCount = 0
    for ((ordinal, candidate) in candidates.withIndex()) {
        val (item, author, labels, albumCover) = candidate
        currentCoroutineContext().ensureActive()
        authors.getOrPut(author.key) { Author(id, author.key, author.name) }
        for (label in labels.distinctBy { it.key }) {
            tags.getOrPut(label.key) { Tag(id, label.key, label.name) }
            val link = VideoTag(id, item.id, label.key)
            linkCount++
            if (!oldLinks.remove(link)) links.add(link)
        }
        val video = Video(
            id, item.id, item.authorKey, item.title, item.summary,
            item.downloadedAtMs, item.publishedAtSec, item.diggCount,
            item.liked, item.collected, item.cloudOnly, homeOrder = ordinal.takeIf { home },
        )
        val before = oldVideos.remove(item.id)
        if (before != video) videos.add(video)
        if (before?.available != true && base.complete) added++
        for (file in item.files() + listOfNotNull(albumCover)) {
            val asset = Asset(id, item.id, file.role, file.path, file.sha256, file.size)
            assetCount++
            if (oldAssets.remove(item.id to file.role) != asset) assets.add(asset)
        }
    }
    oldVideos.values.filter { it.available }.mapTo(videos) { it.copy(available = false) }
    val counts = Counts(candidates.size, authors.size, tags.size, linkCount, assetCount)
    val library = Library(id, scope, sequence, version, digest, bytes, 0, counts)
    for (author in allAuthors(id)) authors.remove(author.authorKey, author)
    for (tag in allTags(id)) tags.remove(tag.tagKey, tag)
    return Changes(
        library, added, authors.values.toList(), tags.values.toList(), videos, assets, links.toList(),
        oldLinks.filterNot { it.videoId in oldVideos }, oldAssets.values.filterNot { it.videoId in oldVideos },
    )
}

private suspend fun <T> List<T>.batches(write: suspend (List<T>) -> Unit) {
    for (start in indices step 400) {
        currentCoroutineContext().ensureActive()
        write(subList(start, minOf(start + 400, size)))
    }
}

internal suspend fun WatchDatabase.commit(base: Baseline, delta: Changes): Library = withTransaction {
    val dao = library()
    val row = delta.library
    if (dao.baseline(row.scope) != base) fail(Problem.REVISION)
    // 首版先建立外键父行。只有最终统计与校验全部通过，事务才变为可见。
    if (base.library == null) dao.insert(row)
    delta.authors.batches(dao::writeAuthors)
    delta.tags.batches(dao::writeTags)
    delta.videos.batches(dao::writeVideos)
    delta.oldLinks.batches(dao::removeLinks)
    delta.oldAssets.batches(dao::removeAssets)
    delta.newLinks.batches(dao::addLinks)
    delta.assets.batches(dao::writeAssets)
    check(dao.counts(row.localId) == row.counts)
    val applied = row.copy(successMs = System.currentTimeMillis())
    dao.update(applied)
    currentCoroutineContext().ensureActive()
    applied
}
