package com.blitz.downloader.data

import com.blitz.downloader.api.AwemeItem
import com.blitz.downloader.api.AwemeMapper
import com.blitz.downloader.data.db.RecoveryFile
import com.blitz.downloader.download.BatchDownloadCoordinator
import com.blitz.downloader.model.RecoveryDetail
import com.blitz.downloader.model.RecoveryNames

/** 只暂存恢复所需字段，各条目保留原位置，以便逐页统计过滤掉的作品。 */
internal class LoadedRecoveryPage(
    val items: List<RecoveryDetail?>, val source: String, val scope: String, val loadedAt: Long,
    val relations: Map<String, RecoveryRelation>,
) {
    companion object {
        fun capture(items: List<AwemeItem>, source: String, scope: String, list: RecoveryListSource? = null): LoadedRecoveryPage {
            val relations = mutableMapOf<String, RecoveryRelation>()
            val details = items.map { item ->
                item.listRecoveryDetail()?.also { detail ->
                    relations[detail.awemeId] = (list ?: RecoveryListSource()).relation(item.userDigged, item.collectStat)
                }
            }
            return LoadedRecoveryPage(details, source, scope, System.currentTimeMillis(), relations)
        }
    }
}

internal fun AwemeItem.listRecoveryDetail(): RecoveryDetail? {
    val id = AwemeMapper.resolveStableAwemeId(this)
    if (id.isBlank() || RecoveryNames.workId(id) != id || !images.isNullOrEmpty() || video == null) return null
    // 普通分页中的 group_id 可以与作品 ID 不同；只有缺少主 ID 时才用它核对备用字段。
    val groupFallback = groupId.takeIf { awemeId.isNullOrBlank() }
    val ids = listOfNotNull(idStr, statistics?.awemeId, groupFallback).map(String::trim).filter(String::isNotEmpty)
    if (ids.any { it != id }) return null
    return RecoveryDetail(id, "video", author?.nickname.orEmpty(), author?.secUid.orEmpty(),
        desc.orEmpty(), createTime, video.duration.toLong(), statistics?.diggCount ?: 0, statistics?.collectCount ?: 0)
}

internal fun historicalVideoNames(detail: RecoveryDetail, nickname: String = detail.author): Set<String> = with(BatchDownloadCoordinator) {
    val author = fileNameAuthor(nickname)
    val description = fileNameDescription(detail.description)
    val stem = author + "_" + description.ifBlank { detail.awemeId }
    buildSet {
        add(stem)
        add(truncateUtf8Bytes(stem, MAX_FILE_NAME_BASE_BYTES).trimEnd('_', ' '))
        // 23b8fa8 之前的版本会把纯话题末尾的井号保留在文件名中。
        val oldText = detail.description.replace(Regex("""[#＃][^\s#＃]+"""), " ").replace(Regex("""\s+"""), " ").trim()
        if (oldText.isNotEmpty()) add(author + "_" + sanitizeFileNameBase(oldText).take(80))
    }
}

internal class ListRecoveryIndex(files: List<RecoveryFile>, private val aliases: RecoveryAuthorAliases = RecoveryAuthorAliases()) {
    // 从实际路径重新解析，兼容升级前扫描保存的 groupKey，并保留用户手动绑定的 ID。
    private val videos = files.filter { it.kind == "VIDEO" }.map { file ->
        val name = checkNotNull(RecoveryNames.parse("videos", file.logicalPath.substringAfterLast('/')))
        file.copy(groupKey = name.group, awemeId = file.awemeId ?: name.work)
    }
    private val byId = videos.filter { it.awemeId != null }.groupBy { it.awemeId }
    private val byName = buildMap<String, MutableList<RecoveryFile>> {
        for (file in videos.filter { it.awemeId == null }) {
            // 描述本身也可能以括号数字结尾，保留字面名称。
            for (name in setOf(RecoveryNames.exactStem(file.logicalPath), file.groupKey)) {
                getOrPut(name) { mutableListOf() }.add(file)
            }
        }
    }
    private val coversByStem = files.filter { it.kind == "COVER" }.groupBy { RecoveryNames.exactStem(it.logicalPath) }

    fun videos(detail: RecoveryDetail): List<RecoveryFile> =
        byId[detail.awemeId] ?: aliases.names(detail).flatMap { nickname ->
            historicalVideoNames(detail, nickname).flatMap { byName[it].orEmpty() }
                .filter { aliases.accepts(it.logicalPath, detail, nickname) }
        }.distinct()

    fun covers(video: RecoveryFile): List<RecoveryFile> = coversByStem[RecoveryNames.exactStem(video.logicalPath)].orEmpty()
}

data class RecoveryPageTotals(
    val added: Int = 0, val existing: Int = 0, val review: Int = 0,
    val unmatched: Int = 0, val skipped: Int = 0, val confirmed: Int = 0, val updated: Int = 0,
)
