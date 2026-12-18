package com.blitz.downloader.data

import android.content.Context
import androidx.room.withTransaction
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.data.db.TagThresholdLearningExample
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.llm.TagThresholdReferenceFrame
import com.blitz.downloader.llm.TagThresholdSuggestion
import com.blitz.downloader.model.ThresholdComparison
import com.blitz.downloader.util.DownloadedMediaFileManager
import com.blitz.downloader.util.ThresholdFrameSelector
import java.io.File

internal class TagThresholdSuggestionLoader(private val context: Context, private val db: AppDatabase, private val dbCache: File = context.cacheDir) {

    /** 由建议仓库的抽帧名额串行调用，避免并发重复解码。 */
    suspend fun load(currentId: String, tags: List<TagEntity>, preference: PreferenceContext?, openAi: Boolean = false,
                     learningIds: Set<String>? = null): List<TagThresholdSuggestion> {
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
        val multi = openAi && VideoSettings.prefs(context).getBoolean("multi",true)
        suspend fun reference(id: String, ordinary: TagEntity): ImagePart? {
            frame(id,ordinary)?.let { return it }
            if (!multi) return null
            // 三类样例都可能没有通过本地清晰度筛选的图，允许使用已经采纳且仍有效的推荐。
            return try {
                val videos = ThresholdVideos(context,db)
                val pair = videos.pair(ordinary.id,false)
                val sample = videos.sample(pair,id) ?: return null
                val file = videos.file(id)
                val choice = ThresholdFrameChoice(context,ordinary.id,id,file)
                val state = choice.selection
                val picks = ApprovedFrames(context,pair,sample.role,sample.takeUnless { it.main }).picks
                val image = picks.firstNotNullOfOrNull { pick ->
                    ThresholdFrameSelector.extract(file,pick.time,1).firstOrNull()?.takeIf(state::accepts)
                } ?: return null
                if (choice.selection != state) return null
                ImagePart(image.jpegBytes,image.hasFace,image.estimatedMs,id)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        }
        val pairs = configured.mapNotNull { (samples, references) ->
            val ordinary = ordinaryTags.getValue(samples.tagId)
            val upper = reference(samples.upperVideoId,ordinary) ?: return@mapNotNull null
            val lower = reference(samples.lowerVideoId,ordinary) ?: return@mapNotNull null
            val rule = preference?.let { context ->
                context.thresholdRules[listOf(ordinary.id, modifier.id).sorted()]?.takeIf {
                    context.thresholdReferenceHashes[ordinary.id] == thresholdReferenceHash(samples, references)
                }
            }
            TagThresholdSuggestion(
                ordinary.id, ordinary.tagName, modifier.id, samples.upperReason, samples.lowerReason, upper, lower, rule,
            ) to references
        }
        if (pairs.isEmpty()) return emptyList()
        if (openAi) {
            // 先覆盖全部主图，再按同类样例轮流给不同标签分配名额，优秀案例最后加入。
            var left = (REFERENCE_IMAGES_WITH_SUPPLEMENTS - pairs.size * 2).coerceAtLeast(0) + if (multi) 4 else 0
            val chosen = pairs.associate { it.first.ordinaryTagId to mutableListOf<TagThresholdReferenceFrame>() }
            val candidates = pairs.map { (pair, refs) ->
                val samples = refs.toSupplements()
                // 小组学习保留旧指纹的顺序。日常限量时交替取两侧，避免一侧占完预算。
                val ordered = if (learningIds != null) samples.byCode().entries.toList() else samples.balanced()
                val extras = ordered.map { (code, sample) ->
                    Triple(ThresholdComparison.imageLabel(code),sample.videoId,sample.reason)
                }
                val excellent = refs.filter { it.kind == TagThresholdLearningExample.EXCELLENT }.mapIndexed { i,row ->
                    Triple("优秀案例 ${i+1}",row.videoId,row.reason)
                }
                pair to (extras to excellent)
            }
            for (rank in 0..1) {
                val lists = candidates.map { if (rank == 0) it.second.first else it.second.second }
                indices@ for (index in 0 until lists.maxOf { it.size }) for (i in lists.indices) {
                    if (left == 0) break@indices
                    val (label,id,reason) = lists[i].getOrNull(index) ?: continue
                    if (id == currentId || (learningIds != null && id !in learningIds)) continue
                    val tag = candidates[i].first.ordinaryTagId
                    val image = reference(id,ordinaryTags.getValue(tag)) ?: continue
                    chosen.getValue(tag) += TagThresholdReferenceFrame(label,reason,image)
                    left--
                }
            }
            return pairs.map { (group,_) -> group.copy(supplements=chosen.getValue(group.ordinaryTagId)) }
        }
        val extraLimit = REFERENCE_IMAGES_WITH_SUPPLEMENTS / pairs.size - 2
        if (extraLimit <= 0) return pairs.map { it.first }
        return pairs.map { (pair, supplements) ->
            val frames = buildList {
                for ((code, sample) in supplements.toSupplements().balanced()) {
                    if (size == extraLimit) break
                    if (sample.videoId == currentId) continue
                    val image = frame(sample.videoId, ordinaryTags.getValue(pair.ordinaryTagId)) ?: continue
                    add(TagThresholdReferenceFrame(ThresholdComparison.imageLabel(code), sample.reason, image))
                }
            }
            pair.copy(supplements = frames)
        }
    }

    private suspend fun frame(id: String, tag: TagEntity): ImagePart? {
        val video = db.downloadedVideoDao().getByAwemeId(id) ?: return null
        if (video.mediaType != "video" || tag.tagName !in db.videoTagDao().getTagsForVideo(id)) return null
        val source = DownloadedMediaFileManager.resolveFile(video.filePath)
        if (!source.isFile || !source.canRead()) return null
        val choice = ThresholdFrameChoice(context, tag.id, id, source)
        val state = choice.selection
        val cache = choice.cache(dbCache, state)
        val chosen = cache.read() ?: ThresholdFrameSelector.extract(source, state.pinned, 1, state::accepts)
            .firstOrNull()?.also(cache::write) ?: return null
        if (choice.selection != state) return null
        return ImagePart(chosen.jpegBytes, chosen.hasFace, chosen.estimatedMs, id)
    }

    private companion object {
        const val REFERENCE_IMAGES_WITH_SUPPLEMENTS = 6
    }
}
