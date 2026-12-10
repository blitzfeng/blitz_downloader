package com.blitz.downloader.data

import com.blitz.downloader.data.db.RecoveryCandidate
import com.blitz.downloader.data.db.UnboundPath
import com.blitz.downloader.data.db.UnmatchedWork
import com.blitz.downloader.download.BatchDownloadCoordinator
import com.blitz.downloader.model.RecoveryDetail
import com.blitz.downloader.model.RecoveryNames
import com.google.gson.Gson

internal data class UnmatchedEntry(val author: String, val file: UnboundPath? = null, val remote: RecoveryCandidate? = null) {
    val key get() = file?.logicalPath ?: remote!!.awemeId
}

internal data class AuthorRankedEntry(val entry: UnmatchedEntry, val videos: Int, val images: Int)

internal fun fileAuthorNames(names: Sequence<String>) = names.filter(String::isNotBlank).sorted()
    .associateBy(BatchDownloadCoordinator::fileNameAuthor)

internal fun authorFromStem(stem: String, known: Map<String, String>): String {
    val separators = stem.indices.filter { stem[it] == '_' }
    return separators.asReversed().firstNotNullOfOrNull { known[stem.take(it)] }
        ?: separators.firstOrNull()?.let { stem.take(it) }.orEmpty()
}

/** 作者分组与人工恢复预览共用同一范围，按已知昵称的最长完整前缀识别。 */
internal fun rankUnmatched(files: List<UnboundPath>, works: List<UnmatchedWork>, known: List<String>,
                           gson: Gson): List<AuthorRankedEntry> {
    val remote = works.map { work ->
        val author = work.detailJson?.let { gson.fromJson(it, RecoveryDetail::class.java)?.author }.orEmpty()
        UnmatchedEntry(author, remote = work.candidate)
    }
    val names = fileAuthorNames(known.asSequence() + remote.asSequence().map { it.author })
    val local = files.map { file ->
        val stem = RecoveryNames.exactStem(file.logicalPath)
        UnmatchedEntry(authorFromStem(stem, names), file)
    }
    val counts = local.filter { it.file?.kind == "VIDEO" && it.author.isNotBlank() }.groupingBy { it.author }.eachCount()
    val images = local.filter { it.file?.kind == "IMAGE" }.groupingBy { it.author }.eachCount()
    return (local + remote).map { AuthorRankedEntry(it, counts[it.author] ?: 0, images[it.author] ?: 0) }.sortedWith(
        compareByDescending<AuthorRankedEntry> { it.videos }.thenBy { it.entry.author.isBlank() }
            .thenBy { it.entry.author }.thenBy { it.entry.file?.kind != "VIDEO" }.thenBy { it.entry.key })
}
