package com.blitz.downloader.data

import com.blitz.downloader.model.CompositeScope
import com.blitz.downloader.model.CompositeRanking
import com.blitz.downloader.model.Attribution
import com.blitz.downloader.model.PreferenceJson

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
                     learningIds:Set<String>?=null, composite:Boolean=false, skip:(String)->Unit={},
                     learningScope:Long?=null, existing:Set<String>?=null):List<TagThresholdSuggestion> {
        val usable = tags.filter { it.id > 0 && it.enableAi && !it.categoryOnly }
        val modifier = usable.firstOrNull { it.tagName == ThresholdComparison.MODIFIER } ?: return emptyList()
        val grouped=openAi && composite
        val ordinaryTags = (if(grouped) usable.withCompositeScopes() else usable)
            .filterNot { it.id==modifier.id }.associateBy { it.id }
        val saved=if(grouped && currentId.isNotBlank()) db.attributionDao().current(currentId).attribution() else null
        val labels=existing ?: if(grouped && currentId.isNotBlank()) db.videoTagDao().getTagsForVideo(currentId).toSet() else emptySet()
        val known=usable.filter { it.canLead() && it.tagName in labels }.map { it.id }.toSet()
        val lead=saved?.members?.singleOrNull { it.role==Attribution.LEAD }?.id?.takeIf { it in known }
        val configured = db.withTransaction {
            val dao = db.tagThresholdDao()
            val all = dao.allExamples()
            if (grouped) skip(when {
                all.none { CompositeScope.isGroup(it.tagId) } -> "尚未设置综合主样例"
                all.any { CompositeScope.isGroup(it.tagId) && currentId in listOf(it.upperVideoId,it.lowerVideoId) } -> "当前作品是综合主样例"
                else -> "没有可用的综合对照"
            })
            val examples = all.filter {
                (learningScope==null || learningScope==it.tagId) && it.tagId in ordinaryTags &&
                    currentId != it.upperVideoId && currentId != it.lowerVideoId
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
        val singles=configured.filter { it.first.tagId>0 }
        val byScope=configured.associateBy { it.first.tagId }
        val order=CompositeRanking.order(byScope.keys.toList(),known,lead)
        val selected=mutableListOf<Pair<TagThresholdSuggestion,List<TagThresholdLearningExample>>>()
        var budget=0
        for ((samples,references) in singles+order.mapNotNull { byScope[it] }) {
            if(CompositeScope.isGroup(samples.tagId) && learningScope==null) {
                if(budget==0) budget=maxOf(REFERENCE_IMAGES_WITH_SUPPLEMENTS,selected.size*2)+if(multi) 4 else 0
                if(selected.size*2+2>budget) {
                    skip("参考图预算不足")
                    break
                }
            }
            val ordinary = ordinaryTags.getValue(samples.tagId)
            val upper = reference(samples.upperVideoId,ordinary) ?: continue
            val lower = reference(samples.lowerVideoId,ordinary) ?: continue
            if (CompositeScope.isGroup(ordinary.id) && upper.jpegBytes.contentEquals(lower.jpegBytes)) {
                skip("综合两侧主图重复")
                continue
            }
            val rule = preference?.let { context ->
                context.thresholdRules[listOf(ordinary.id, modifier.id).sorted()]?.takeIf {
                    context.thresholdReferenceHashes[ordinary.id] == db.referenceHash(samples, references)
                }
            }
            selected += TagThresholdSuggestion(
                ordinary.id, ordinary.tagName, modifier.id, db.annotatedReason(ordinary.id,samples.upperVideoId,samples.upperReason),
                db.annotatedReason(ordinary.id,samples.lowerVideoId,samples.lowerReason), upper, lower, rule,
            ) to references
        }
        val pairs=selected
        if(budget==0) budget=maxOf(REFERENCE_IMAGES_WITH_SUPPLEMENTS,pairs.count { it.first.ordinaryTagId>0 }*2)+if(multi) 4 else 0
        if (pairs.isEmpty()) return emptyList()
        if (openAi) {
            // 先覆盖全部主图，再按同类样例轮流给不同标签分配名额，优秀案例最后加入。
            var left = (budget - pairs.size*2).coerceAtLeast(0)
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
                val scope=pair.ordinaryTagId
                val owner=CompositeScope.lead(scope)
                if(owner==null || learningIds!=null || known.isEmpty()) pair to (extras to excellent)
                else {
                    val annotations=db.attributionDao().annotations(scope).associate { row ->
                        row.video to PreferenceJson.decode<Attribution>(row.payload)?.ids.orEmpty().toSet()
                    }
                    val unmarked=refs.map { it.videoId }.filterNot { it in annotations }
                    val tagged=unmarked.chunked(400).flatMap { db.videoTagDao().getTagsForVideos(it) }
                        .groupBy { it.awemeId }
                    val names=usable.filter { it.canLead() }.associate { it.tagName to it.id }
                    val target=(saved?.ids?.toSet()?.intersect(known)?.takeIf { owner==lead && it.size>1 } ?: known)-owner
                    fun score(video:String):Double {
                        val ids=annotations[video] ?: tagged[video].orEmpty().mapNotNull { names[it.tagName] }.toSet()
                        return CompositeRanking.similarity(target,ids.intersect(ordinaryTags.keys)-owner)
                    }
                    pair to (extras.sortedByDescending { score(it.second) } to excellent.sortedByDescending { score(it.second) })
                }
            }
            val ranked=candidates.sortedBy { (group,_) ->
                when {
                    CompositeScope.lead(group.ordinaryTagId) in known -> 0
                    group.ordinaryTagId==CompositeScope.KEY -> 2
                    else -> 1
                }
            }
            for (rank in 0..1) {
                val lists = ranked.map { if (rank == 0) it.second.first else it.second.second }
                indices@ for (index in 0 until lists.maxOf { it.size }) for (i in lists.indices) {
                    if (left == 0) break@indices
                    val (label,id,reason) = lists[i].getOrNull(index) ?: continue
                    if (id == currentId || (learningIds != null && id !in learningIds)) continue
                    val tag = ranked[i].first.ordinaryTagId
                    val image = reference(id,ordinaryTags.getValue(tag)) ?: continue
                    chosen.getValue(tag) += TagThresholdReferenceFrame(label,db.annotatedReason(tag,id,reason),image)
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
        if (video.mediaType != "video" || !CompositeScope.isGroup(tag.id) && tag.tagName !in db.videoTagDao().getTagsForVideo(id)) return null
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
