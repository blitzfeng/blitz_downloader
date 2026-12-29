package com.blitzfeng.blitzwatch.data

import com.blitz.core.cloud.CloudV1
import com.blitz.core.cloud.Item
import com.blitz.core.cloud.Label
import com.blitz.core.cloud.PublicCommit

internal data class VideoCandidate(val item: Item, val author: Label, val tags: List<Label>,
    val albumCover: com.blitz.core.cloud.Member? = null)

internal data class VideoCatalog(val commit: PublicCommit, val videos: List<VideoCandidate>)

/** 整版校验通过后再按索引原序筛选，损坏的图集也会阻止交付候选。 */
internal fun readVideoCatalog(
    expectedLibraryId: String,
    fileName: String,
    commitBytes: ByteArray,
    catalogBytes: ByteArray
): VideoCatalog {
    val commit = CloudV1.readCommit(expectedLibraryId, fileName, commitBytes)
    return readVideoCatalog(commit, catalogBytes)
}

internal fun readVideoCatalog(commit: PublicCommit, catalogBytes: ByteArray): VideoCatalog {
    val catalog = CloudV1.readCatalog(commit, catalogBytes)
    val authors = catalog.authors.associateBy { it.key }
    val tags = catalog.tags.associateBy { it.key }
    val videos = catalog.items.mapNotNull { item ->
        if (item.type != "video") return@mapNotNull null
        VideoCandidate(item, authors.getValue(item.authorKey), item.tagKeys.map(tags::getValue))
    }
    return VideoCatalog(commit, videos)
}
