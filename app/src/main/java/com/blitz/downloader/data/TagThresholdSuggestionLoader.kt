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
    suspend fun load(currentId: String, tags: List<TagEntity>, preference: PreferenceContext?): List<TagThresholdSuggestion> {
        val usable = tags.filter { it.id > 0 && it.enableAi && !it.categoryOnly }
        val modifier = usable.firstOrNull { it.tagName == ThresholdComparison.MODIFIER } ?: return emptyList()
        val ordinaryTags = usable.filterNot { it.id == modifier.id }.associateBy { it.id }
        val configured = db.withTransaction {
            val dao = db.tagThresholdDao()
            val examples = dao.allExamples().filter {
                it.tagId in ordinaryTags && currentId != it.upperVideoId && currentId != it.lowerVideoId
            }
            if (examples.isEmpty()) return@withTransaction emptyList()
            val references = dao.allReferences().groupBy { it.tagId }
            examples.map { it to references[it.tagId].orEmpty() }
        }
        val pairs = configured.mapNotNull { (samples, references) ->
            val ordinary = ordinaryTags.getValue(samples.tagId)
            val upper = frame(samples.upperVideoId, ordinary.tagName) ?: return@mapNotNull null
            val lower = frame(samples.lowerVideoId, ordinary.tagName) ?: return@mapNotNull null
            val rule = preference?.let { context ->
                context.thresholdRules[listOf(ordinary.id, modifier.id).sorted()]?.takeIf {
                    context.thresholdReferenceHashes[ordinary.id] == thresholdReferenceHash(samples, references)
                }
            }
            TagThresholdSuggestion(
                ordinary.id, ordinary.tagName, modifier.id, samples.upperReason, samples.lowerReason, upper, lower, rule,
            ) to references.toSupplements()
        }
        if (pairs.isEmpty()) return emptyList()
        val extraLimit = REFERENCE_IMAGES_WITH_SUPPLEMENTS / pairs.size - 2
        if (extraLimit <= 0) return pairs.map { it.first }
        return pairs.map { (pair, supplements) ->
            val frames = buildList {
                for ((code, sample) in supplements.byCode()) {
                    if (size == extraLimit) break
                    if (sample.videoId == currentId) continue
                    val image = frame(sample.videoId, pair.ordinaryTagName) ?: continue
                    add(TagThresholdReferenceFrame(ThresholdComparison.imageLabel(code), sample.reason, image))
                }
            }
            pair.copy(supplements = frames)
        }
    }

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

    private companion object {
        const val REFERENCE_IMAGES_WITH_SUPPLEMENTS = 6
    }
}
