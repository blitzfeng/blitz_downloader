package com.blitz.downloader.data

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.*
import com.blitz.downloader.llm.providers.VideoFinding
import com.blitz.downloader.model.*
import com.blitz.downloader.util.*
import java.io.File

internal data class FramePickRecord(val node: String, val requested: Long, val time: Long, val reason: String) {
    val key get() = "$node:$requested"
}

internal class ApprovedFrames(private val c: Context, pair: VideoPair, role: String, extra: VideoSample? = null) {
    private val prefs = VideoSettings.prefs(c)
    private val legacy = sha256(VideoSettings.install(c)+pair.fingerprint+role+
        (extra?.let { PreferenceJson.hash(PreferenceJson.encode(it)) } ?: ""))
    private val name = sha256(VideoSettings.install(c) + "visual:" + pair.copy(
        upper=pair.upper.copy(reason=""), lower=pair.lower.copy(reason="")).fingerprint + role +
        (extra?.let { PreferenceJson.hash(PreferenceJson.encode(it.copy(clip=it.clip.copy(reason="")))) } ?: ""))
    init {
        if (!prefs.contains(name) && prefs.contains(legacy))
            prefs.edit().putString(name,prefs.getString(legacy,null)).apply()
        if (!prefs.contains("ignore:$name") && prefs.contains("ignore:$legacy"))
            prefs.edit().putStringSet("ignore:$name",prefs.getStringSet("ignore:$legacy",emptySet())).apply()
    }
    var picks: List<FramePickRecord>
        get() = PreferenceJson.decode<List<FramePickRecord>>(prefs.getString(name,null) ?: "[]").orEmpty()
        set(list) { require(list.size <= 3); prefs.edit().putString(name,PreferenceJson.encode(list)).apply(); ThresholdVideoCleanup.framesChanged() }
    fun ignored() = prefs.getStringSet("ignore:$name", emptySet()).orEmpty()
    fun ignore(key: String) = prefs.edit().putStringSet("ignore:$name",ignored()+key).apply()
}

internal data class CandidateFrame(val pick: FramePickRecord, val frame: ImagePart, val adopted: Boolean)

internal object OpenAiThresholdFrames {
    /** 返回空值表示容量已满，保留原选择，等用户指定替换项。 */
    fun replace(picks: List<FramePickRecord>, pinned: Long?, time: Long, incoming: FramePickRecord?,
                remove: FramePickRecord?): List<FramePickRecord>? {
        val remaining = picks.filterNot { it==remove || it.time==time }
        val capacity = if (incoming==null || pinned!=null) 2 else 3
        return (remaining+listOfNotNull(incoming)).takeIf { it.size <= capacity }
    }

    fun allocate(sizes: List<Int>, mainCount: Int = sizes.size, budgetBase:Int=mainCount): List<Int> {
        val result = sizes.map { minOf(it,1) }.toMutableList()
        var remaining = minOf(4, maxOf(6,budgetBase) + 4 - result.sum())
        for (round in 2..3) for (i in sizes.indices) if (remaining > 0 && sizes[i] >= round) {
            result[i]++
            remaining--
        }
        return result
    }

    private fun nearest(file: File, time: Long): Long? {
        val reader = MediaExtractor()
        return try {
            reader.setDataSource(file.path)
            val index = (0 until reader.trackCount).firstOrNull {
                reader.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return null
            reader.selectTrack(index)
            val us = time*1000
            reader.seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var previous = reader.sampleTime
            while (reader.sampleTime in 0 until us) {
                previous = reader.sampleTime
                if (!reader.advance()) break
            }
            listOf(previous,reader.sampleTime).filter { it>=0 }.minByOrNull { kotlin.math.abs(it-us) }
                ?.takeIf { kotlin.math.abs(it-us) <= 100_000 }?.let { (it+500)/1000 }
        } catch (_: Exception) { null } finally { reader.release() }
    }

    private fun quality(image: ImagePart): ThresholdFrameSelector.Quality? {
        val bytes = image.jpegBytes
        val bitmap = BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return null
        return try { ThresholdFrameSelector.measure(bitmap) } finally { bitmap.recycle() }
    }

    private class Unique {
        val qualities = mutableListOf<ThresholdFrameSelector.Quality>()
        fun add(image: ImagePart): Boolean {
            val quality = quality(image) ?: return false
            if (qualities.any { ThresholdFrameSelector.similar(it,quality) }) return false
            qualities += quality
            return true
        }
    }

    suspend fun candidates(c: Context, pair: VideoPair, role: String, file: File,
        state: FrameSelection, nodes: List<AiPreferenceNodeEntity>, extra: VideoSample? = null): List<CandidateFrame> {
        val choices = ApprovedFrames(c,pair,role,extra)
        val accepted = choices.picks
        val seen = Unique()
        state.pinned?.let { ThresholdFrameSelector.extract(file,it,1).firstOrNull()?.let(seen::add) }
        val sample = extra ?: when (role) {
            "upper" -> VideoSample(role,pair.upper)
            "lower" -> VideoSample(role,pair.lower)
            else -> null
        }
        val target = if(CompositeScope.isGroup(pair.tag) && sample!=null)
            VideoPlan(pair,VideoSettings.permission(c),sample) else null
        val records = nodes.flatMap { node ->
            if (node.status!="SUCCEEDED" || node.inputHash!=PreferenceJson.hash(node.inputJson)) return@flatMap emptyList()
            val plan = PreferenceJson.decode<VideoPlan>(node.inputJson) ?: return@flatMap emptyList()
            val finding = PreferenceJson.decode<VideoFinding>(node.outputJson ?: "") ?: return@flatMap emptyList()
            val compatible = when {
                role in plan.clips && plan.rebind(pair,sample)!=null -> finding
                target!=null -> plan.observationFor(target,finding)
                else -> null
            }
            compatible?.frames.orEmpty().filter { it.role == role }.map { FramePickRecord(node.nodeId,it.ms,it.ms,it.reason) }
        }
        return (accepted + records).distinctBy { it.key }.mapNotNull { record ->
            if (record.key in choices.ignored()) return@mapNotNull null
            val actual = nearest(file, record.requested) ?: return@mapNotNull null
            val image = ThresholdFrameSelector.extract(file,actual,1).firstOrNull() ?: return@mapNotNull null
            if (!state.accepts(image) || !seen.add(image)) return@mapNotNull null
            CandidateFrame(record.copy(time=actual),image,record in accepted)
        }
    }

    private fun side(c: Context, tag: Long, primary: ImagePart, file: File, approved: List<FramePickRecord>): List<Pair<String,ImagePart>> {
        val id = primary.source ?: return listOf("自动" to primary)
        val choice = ThresholdFrameChoice(c,tag,id,file)
        val state = choice.selection
        val seen = Unique()
        val result = mutableListOf<Pair<String,ImagePart>>()
        fun put(source: String, image: ImagePart) {
            if (result.size < 3 && state.accepts(image) && seen.add(image))
                result += source to ImagePart(image.jpegBytes,image.hasFace,image.estimatedMs,id)
        }
        if (state.pinned != null) put("手选",primary)
        val key = sha256("seq2:${choice.cacheKey(state.pinned)}:${state.key}:${state.excluded.sorted()}:${approved.map { it.time }}")
        fun cached(slot: String) = ThresholdFrameCache(File(c.cacheDir,"threshold-reference-frames/$key-$slot.frame"))
        approved.forEach { pick ->
            val cache = cached("ai-${pick.time}")
            val image = cache.read() ?: ThresholdFrameSelector.extract(file,pick.time,1).firstOrNull()?.also(cache::write)
            if (image != null) put("AI 已采纳",image)
        }
        if (state.pinned == null) put("自动",primary)
        if (result.size < 3) {
            val count = File(c.cacheDir,"threshold-reference-frames/$key.count")
            val n = runCatching { count.readText().toInt() }.getOrNull()?.takeIf { it in 1..3 }
            val local = (0 until (n ?: 0)).mapNotNull { cached("auto-$it").read() }
            val auto = if (local.size == n) local else ThresholdFrameSelector.extract(file,null,3,state::accepts).take(3).also { list ->
                list.forEachIndexed { i,image -> cached("auto-$i").write(image) }
                runCatching { count.writeText(list.size.toString()) }
            }
            auto.forEach { put("自动",it) }
        }
        return if (choice.selection == state) result else emptyList()
    }

    suspend fun enhance(c: Context, db: AppDatabase, groups: List<TagThresholdSuggestion>, preference: PreferenceContext?): List<TagThresholdSuggestion> {
        if (groups.isEmpty()) return groups
        val multi = VideoSettings.prefs(c).getBoolean("multi",true)
        val videos = ThresholdVideos(c,db)
        val list = groups.sortedBy { if(it.ordinaryTagId>0) it.ordinaryTagId else Long.MAX_VALUE }.mapNotNull { group ->
            val hash = listOf(group.ordinaryTagId,group.modifierTagId).sorted()
            val addition = preference?.videoRules?.get(hash)
            val joined = preference?.fusedRules?.get(hash)
            val base = when {
                joined != null && group.preferenceRule != null -> group.copy(preferenceRule = joined)
                addition != null -> group.copy(preferenceRule =
                    listOfNotNull(group.preferenceRule, "动态差异："+addition).joinToString("\n"))
                else -> group
            }
            if (!multi) return@mapNotNull base to emptyList()
            val pair = try { videos.pair(group.ordinaryTagId,false) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
            val sides = (listOf(group.upperFrame,group.lowerFrame) + group.supplements.map { it.frame }).map { primary ->
                val id = primary.source
                val video = id?.let { db.downloadedVideoDao().getByAwemeId(it) }
                if (video == null) return@map listOf("自动" to primary)
                val sample = try { pair?.let { videos.sample(it,video.awemeId) } }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
                val picks = if (sample != null && pair != null)
                    ApprovedFrames(c,pair,sample.role,sample.takeUnless { it.main }).picks else emptyList()
                side(c,group.ordinaryTagId,primary,DownloadedMediaFileManager.resolveFile(video.filePath),picks)
            }
            if (sides.take(2).any { it.isEmpty() }) null else base to sides
        }
        if (!multi) return list.map { it.first }
        val indices = list.flatMapIndexed { g, (_,sides) -> sides.indices.map { g to it } }
            .sortedBy { (g,i) -> when {
                i < 2 -> 0
                list[g].first.supplements[i-2].label.startsWith("优秀案例") -> 2
                else -> 1
            } }
        val sizes = indices.map { (g,i) -> list[g].second[i].size }
        val slots = indices.zip(allocate(sizes, list.size * 2,list.count { it.first.ordinaryTagId>0 }*2)).toMap()
        return list.mapIndexed { g,(group,sides) ->
            val labels = listOf(ThresholdComparison.UPPER_LABEL,ThresholdComparison.LOWER_LABEL) +
                group.supplements.map { it.label }
            group.copy(sequence = sides.flatMapIndexed { i,side ->
                side.take(slots.getValue(g to i)).mapIndexed { j,(source,frame) ->
                    group.referenceLabel("${labels[i]} · ${j+1} · $source · ${frame.estimatedMs} ms") to frame
                }
            }, supplements=group.supplements.filterIndexed { i,_ -> sides[i+2].isNotEmpty() })
        }
    }
}
