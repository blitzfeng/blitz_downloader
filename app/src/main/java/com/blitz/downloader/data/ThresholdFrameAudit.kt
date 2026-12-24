package com.blitz.downloader.data

import android.content.Context
import androidx.room.withTransaction
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.model.ThresholdComparison
import com.blitz.downloader.service.AiWorkGate
import com.blitz.downloader.util.FrameIssue
import com.blitz.downloader.util.DownloadedMediaFileManager
import com.blitz.downloader.util.ThresholdFrameSelector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

internal data class AuditSample(
    val tagId: Long, val tagName: String, val videoId: String, val label: String, val reason: String,
)

internal data class CheckedFrame(
    val sample: AuditSample,
    val selection: FrameSelection? = null,
    val image: ImagePart? = null,
    val ordinary: Boolean = false,
    val comparison: Boolean = false,
    val cacheStamp: String? = null,
    val issues: Set<FrameIssue> = setOf(FrameIssue.MISSING),
) {
    val id = "${sample.tagId}:${sample.videoId}:${image?.jpegBytes?.digest()}"
    val removable get() = image != null && selection != null && FrameIssue.MISSING !in issues
}

/** 只读样例表。删除只作用于本机选帧设置和可再生缓存。 */
internal class ThresholdFrameAudit(private val context: Context, private val db: AppDatabase) {
    private suspend fun samples(tagId: Long?): List<AuditSample> = db.withTransaction {
        val dao = db.tagThresholdDao()
        val tags = db.tagDao().getAllEntities().withCompositeScopes().associateBy { it.id }
        val refs = dao.allReferences().groupBy { it.tagId }
        buildList {
            for (pair in dao.allExamples()) {
                if (tagId != null && pair.tagId != tagId) continue
                val tag = tags[pair.tagId] ?: continue
                fun sample(id: String, label: String, reason: String) {
                    add(AuditSample(tag.id, tag.tagName, id, label, reason))
                }
                sample(pair.upperVideoId, ThresholdComparison.UPPER_LABEL, pair.upperReason)
                sample(pair.lowerVideoId, ThresholdComparison.LOWER_LABEL, pair.lowerReason)
                for ((code, extra) in refs[tag.id].orEmpty().toSupplements().byCode()) {
                    sample(extra.videoId, ThresholdComparison.imageLabel(code), extra.reason)
                }
                refs[tag.id].orEmpty().filter { it.kind == com.blitz.downloader.data.db.TagThresholdLearningExample.EXCELLENT }
                    .forEachIndexed { index, row -> sample(row.videoId, "优秀案例 ${index+1}", row.reason) }
            }
        }
    }

    private suspend fun source(sample: AuditSample): File? {
        val video = db.downloadedVideoDao().getByAwemeId(sample.videoId) ?: return null
        if (video.mediaType != "video") return null
        return DownloadedMediaFileManager.resolveFile(video.filePath)
            .takeIf { it.isFile && it.canRead() }
    }

    suspend fun check(tagId: Long?, progress: (Int, Int) -> Unit): List<CheckedFrame> = withContext(Dispatchers.IO) {
        val samples = samples(tagId)
        val result = mutableListOf<CheckedFrame>()
        for ((index, sample) in samples.withIndex()) {
            currentCoroutineContext().ensureActive()
            progress(index + 1, samples.size)
            val file = source(sample)
            val rows = if (file == null) emptyList() else inspect(sample, file)
            result += rows.ifEmpty { listOf(CheckedFrame(sample)) }
        }
        result.sortedBy { it.issues.isEmpty() }
    }

    private fun inspect(sample: AuditSample, file: File): List<CheckedFrame> {
        val choice = ThresholdFrameChoice(context, sample.tagId, sample.videoId, file)
        val selection = choice.selection
        val cached = choice.cache(context.cacheDir, selection).read()
        var peers = emptyList<ThresholdFrameSelector.Quality>()
        val comparison = ThresholdFrameSelector.extract(file, selection.pinned, 2, selection::accepts) { peers = it }
        val ordinary = cached ?: comparison.firstOrNull()
        // 缓存与新优选偶尔取到不同的图，两边都要让用户看到，按字节合并同图。
        return (listOfNotNull(ordinary) + comparison).distinctBy { it.jpegBytes.digest() }.map { image ->
            CheckedFrame(sample, selection, image, ordinary = image === ordinary,
                comparison = comparison.any { it.jpegBytes.contentEquals(image.jpegBytes) },
                cacheStamp = cached?.stamp(),
                issues = ThresholdFrameSelector.issues(image.jpegBytes, peers))
        }
    }

    suspend fun remove(selected: List<CheckedFrame>): Int = withContext(Dispatchers.IO) {
        require(selected.isNotEmpty() && selected.all { it.removable })
        val owner = "threshold-check:${newUuid()}"
        check(AiWorkGate.acquire(owner)) { "其他 AI 任务正在进行，请稍后再确认" }
        try {
            val latest = samples(null).toSet()
            // 旧的自动缓存可能被多个标签共用，在清理任何一份前先核对所有标签。
            val verified = selected.distinctBy { it.id }.groupBy { it.sample }.mapNotNull { (sample, rows) ->
                if (sample !in latest) return@mapNotNull null
                val file = source(sample) ?: return@mapNotNull null
                val choice = ThresholdFrameChoice(context, sample.tagId, sample.videoId, file)
                val expected = choice.selection
                val stamp = choice.cache(context.cacheDir, expected).read()?.stamp()
                if (rows.any { it.selection != expected || it.cacheStamp != stamp }) return@mapNotNull null
                Triple(choice, expected, rows.map { requireNotNull(it.image) })
            }
            verified.sumOf { (choice, expected, images) ->
                if (choice.remove(context.cacheDir, expected, images)) images.size else 0
            }
        } finally {
            AiWorkGate.release(owner)
        }
    }

    private fun ImagePart.stamp() = "$estimatedMs:${jpegBytes.digest()}"
}
