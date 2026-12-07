package com.blitz.downloader.data

import android.util.AtomicFile
import androidx.room.withTransaction
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.llm.TagThresholdReferenceFrame
import com.blitz.downloader.llm.TagThresholdSuggestion
import com.blitz.downloader.model.ThresholdComparison
import com.blitz.downloader.model.sha256
import com.blitz.downloader.util.DownloadedMediaFileManager
import com.blitz.downloader.util.VideoFrameExtractor
import java.io.File
import java.io.IOException

internal class TagThresholdSuggestionLoader(dbCache: File, private val db: AppDatabase) {
    private val cache = File(dbCache, "threshold-reference-frames")

    /** 由建议仓库的抽帧名额串行调用，避免并发重复解码。 */
    suspend fun load(currentId: String, tags: List<TagEntity>, preference: PreferenceContext?): TagThresholdSuggestion? {
        val ordinary = tags.firstOrNull { it.tagName == "纯欲" && isUsable(it) } ?: return null
        val modifier = tags.firstOrNull { it.tagName == ThresholdComparison.MODIFIER && isUsable(it) } ?: return null
        val prepared = db.withTransaction {
            val dao = db.tagThresholdDao()
            val samples = dao.examples(ordinary.id) ?: return@withTransaction null
            val references = dao.references(ordinary.id)
            val rule = preference?.let { context ->
                context.thresholdRules[listOf(ordinary.id, modifier.id).sorted()]?.takeIf {
                    context.thresholdReferenceHashes[ordinary.id] == thresholdReferenceHash(samples, references)
                }
            }
            Triple(samples, rule, references.toSupplements())
        } ?: return null
        val (samples, rule, supplements) = prepared
        if (currentId in setOf(samples.upperVideoId, samples.lowerVideoId)) return null
        val upper = frame(samples.upperVideoId, ordinary.tagName) ?: return null
        val lower = frame(samples.lowerVideoId, ordinary.tagName) ?: return null
        return TagThresholdSuggestion(
            ordinary.id, ordinary.tagName, modifier.id, samples.upperReason, samples.lowerReason,
            upper, lower, rule, supplements.byCode().mapNotNull { (code, sample) ->
                if (sample.videoId == currentId) null
                else frame(sample.videoId, ordinary.tagName)?.let {
                    TagThresholdReferenceFrame(ThresholdComparison.imageLabel(code), sample.reason, it)
                }
            },
        )
    }

    private fun isUsable(tag: TagEntity) = tag.id > 0 && tag.enableAi && !tag.categoryOnly

    private suspend fun frame(id: String, tagName: String): ImagePart? {
        val video = db.downloadedVideoDao().getByAwemeId(id) ?: return null
        if (video.mediaType != "video" || tagName !in db.videoTagDao().getTagsForVideo(id)) return null
        val source = DownloadedMediaFileManager.resolveFile(video.filePath)
        if (!source.isFile || !source.canRead()) return null
        val key = sha256("${source.path}:${source.length()}:${source.lastModified()}")
        val cached = AtomicFile(File(cache, "$key.jpg"))
        val bytes = try { cached.readFully() } catch (_: IOException) { null }
        if (bytes != null && bytes.isNotEmpty()) return ImagePart(bytes, false)
        val frames = VideoFrameExtractor.extract(source)
        val chosen = frames.firstOrNull { it.hasFace } ?: frames.firstOrNull() ?: return null
        try {
            val output = cached.startWrite()
            try {
                output.write(chosen.jpegBytes)
                cached.finishWrite(output)
            } catch (error: IOException) {
                cached.failWrite(output)
                throw error
            }
        } catch (_: IOException) {
            // 写缓存失败仍可以使用本次提取的画面。
        }
        return chosen
    }
}
