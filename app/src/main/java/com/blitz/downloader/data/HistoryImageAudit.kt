package com.blitz.downloader.data

import android.content.Context
import com.blitz.downloader.data.db.AiReferenceRow
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.model.sha256
import com.blitz.downloader.service.AiWorkGate
import com.blitz.downloader.util.DownloadedMediaFileManager
import com.blitz.downloader.util.FrameIssue
import com.blitz.downloader.util.ThresholdFrameSelector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File

internal data class HistoryImage(val videoId: String, val path: String) {
    val key = sha256("$videoId:$path")
}

internal data class CheckedHistoryImage(
    val image: HistoryImage,
    val feedback: List<AiReferenceRow>,
    val number: Int,
    val digest: String?,
    val sceneAvailable: Boolean,
    val issues: Set<FrameIssue>,
) {
    val removable get() = digest != null && FrameIssue.MISSING !in issues
}

private fun AiReferenceRow.image() = evidenceImagePath?.takeIf { it.isNotBlank() }?.let { HistoryImage(awemeId, it) }

/** 反馈和学习有时使用同一份证据。按作品、路径和实际内容排除历史引用，绝不删除源文件。 */
internal class HistoryImageAudit(
    private val context: Context,
    private val db: AppDatabase,
    private val root: File? = null,
) {
    private val excluded = context.getSharedPreferences("history-reference-images", Context.MODE_PRIVATE)
    private val revision = MutableStateFlow(0L)
    private val dao = db.aiReferenceDao()

    private fun read(image: HistoryImage): ByteArray? = runCatching {
        val file = DownloadedMediaFileManager.resolveFile(image.path,
            root ?: DownloadedMediaFileManager.getExternalStorageDirectorySafely())
        val length = file.length()
        if (!file.isFile || length !in 1L..4_194_304L) return null
        ByteArray(length.toInt()).also { bytes ->
            file.inputStream().use { stream ->
                java.io.DataInputStream(stream).readFully(bytes)
                if (stream.read() >= 0) return null
            }
        }
    }.getOrNull()

    private fun removed(image: HistoryImage, digest: String) =
        digest in excluded.getStringSet(image.key, emptySet()).orEmpty()

    fun loadForSuggestion(videoId: String, path: String): ImagePart? {
        val image = HistoryImage(videoId, path)
        val bytes = read(image) ?: return null
        if (excluded.contains(image.key) && removed(image, bytes.digest())) return null
        return ImagePart(com.blitz.downloader.util.AiFrameImage.forRequest(bytes), false)
    }

    /** 保留文字反馈。只对有删除记录的路径重读摘要，允许同一帧号被新内容替换。 */
    fun visibleRows() = dao.observeReferenceRows().combine(revision) { rows, _ ->
        val hidden = mutableMapOf<HistoryImage, Boolean>()
        rows.map { row ->
            val image = row.image() ?: return@map row
            if (hidden.getOrPut(image) {
                    excluded.contains(image.key) && (read(image)?.let { removed(image, it.digest()) } ?: true)
                }) row.copy(evidenceImagePath = null) else row
        }
    }.flowOn(Dispatchers.IO)

    suspend fun check(videoIds: Set<String>, progress: (Int, Int) -> Unit): List<CheckedHistoryImage> =
        withContext(Dispatchers.IO) {
            val groups = visibleRows().first().filter { it.awemeId in videoIds && it.image() != null }
                .groupBy { it.awemeId }
            val result = mutableListOf<CheckedHistoryImage>()
            for ((index, entry) in groups.entries.withIndex()) {
                currentCoroutineContext().ensureActive()
                progress(index + 1, groups.size)
                val video = db.downloadedVideoDao().getByAwemeId(entry.key)
                val uri = video?.takeIf { it.mediaType == "video" && it.filePath.isNotBlank() }?.let {
                    runCatching { DownloadedMediaReadResolver(context).uriFor(it.filePath) }.getOrNull()
                }
                val peers = uri?.let { ThresholdFrameSelector.sceneSamples(context, it) }.orEmpty()
                val sceneAvailable = peers.count { it.clipped <= 0.65 && it.contrast >= 10 } >= 5
                val pictures = entry.value.groupBy { requireNotNull(it.image()) }
                for ((number, picture) in pictures.entries.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val bytes = read(picture.key)
                    val issues = bytes?.let { ThresholdFrameSelector.issues(it, peers) } ?: setOf(FrameIssue.MISSING)
                    result += CheckedHistoryImage(picture.key, picture.value, number + 1,
                        bytes?.digest(), sceneAvailable, issues)
                }
            }
            result.sortedBy { it.issues.isEmpty() }
        }

    // 长列表仅在显示和确认时按需读取，避免把所有 JPEG 保留在内存。
    fun preview(row: CheckedHistoryImage): ByteArray? =
        read(row.image)?.takeIf { it.digest() == row.digest }

    suspend fun remove(selected: List<CheckedHistoryImage>): Int = withContext(Dispatchers.IO) {
        require(selected.isNotEmpty() && selected.all { it.removable })
        val owner = "history-image-check:${newUuid()}"
        check(AiWorkGate.acquire(owner)) { "其他 AI 任务正在进行，请稍后再确认" }
        try {
            val current = dao.observeReferenceRows().first().groupBy { it.image() }
            val editor = excluded.edit()
            var count = 0
            for (row in selected.distinctBy { it.image }) {
                currentCoroutineContext().ensureActive()
                val image = row.image
                val digest = requireNotNull(row.digest)
                if (current[image] != row.feedback || removed(image, digest) || preview(row) == null) continue
                editor.putStringSet(image.key, excluded.getStringSet(image.key, emptySet()).orEmpty() + digest)
                count++
            }
            if (count > 0) {
                val saved = editor.commit()
                revision.update { it + 1 }
                check(saved) { "保存失败，请检查存储空间并重新检查" }
            }
            count
        } finally {
            AiWorkGate.release(owner)
        }
    }
}
