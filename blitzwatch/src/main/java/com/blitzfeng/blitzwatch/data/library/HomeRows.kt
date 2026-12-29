package com.blitzfeng.blitzwatch.data.library

import androidx.room.Embedded

internal data class HomeRow(
    val videoId: String,
    val title: String,
    val folder: String,
    val groupTitle: String,
    val modified: Long?,
    @Embedded(prefix = "cover_") val cover: Cover?,
    @Embedded(prefix = "album_") val album: Cover?,
    val positionMs: Long?,
    val updatedMs: Long?,
    val intent: PlayIntent?,
) {
    val resumable get() = (positionMs ?: 0L) > 0 && intent != PlayIntent.ENDED
}

internal enum class HomeOrder(val title: String) { NAME("按名称"), MODIFIED("最近修改") }

internal data class HomeListing(val directories: List<String>, val videos: List<HomeRow>)

internal fun homeListing(
    rows: List<HomeRow>, folder: String?, term: String, order: HomeOrder,
): HomeListing {
    val prefix = folder?.takeIf { it.isNotEmpty() }?.plus("/").orEmpty()
    val needle = term.trim()
    val folders = sortedSetOf<String>()
    val direct = rows.filter { row ->
        val matched = row.title.contains(needle, true) || row.folder.contains(needle, true)
        when {
            !matched -> false
            folder == null || row.folder == folder -> true
            else -> {
                if (row.folder.startsWith(prefix)) folders += row.folder.removePrefix(prefix).substringBefore('/')
                false
            }
        }
    }
    return HomeListing(folders.toList(), when (order) {
        HomeOrder.NAME -> direct.sortedBy { it.title }
        HomeOrder.MODIFIED -> direct.sortedByDescending { it.modified }
    })
}
