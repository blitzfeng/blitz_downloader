package com.blitz.downloader.data

import com.blitz.downloader.model.CompositeScope

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.room.withTransaction
import com.blitz.downloader.config.*
import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.OpenAiUsage
import com.blitz.downloader.llm.providers.*
import com.blitz.downloader.model.*
import com.blitz.downloader.util.DownloadedMediaFileManager
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

internal data class Clip(val id: String, val reason: String, val bytes: Long, val hash: String, val duration: Long)
internal data class VideoPair(val tag: Long, val name: String, val modifier: Long, val definition: String,
    val upper: Clip, val lower: Clip, val version: String = "v1:" + ThresholdVideoProtocol.MODEL) {
    val scope get() = listOf(tag, modifier).sorted()
    val key get() = "threshold:" + scope.joinToString(",")
    val fingerprint get() = PreferenceJson.hash(PreferenceJson.encode(this))
    fun prompt() = "$definition\n刚达标 · ${ThresholdBasis.prompt(upper.reason)}\n略低 · ${ThresholdBasis.prompt(lower.reason)}"
}
internal data class VideoSample(val role: String, val clip: Clip) {
    val title get() = ThresholdVideoProtocol.titles.getValue(role)
    val main get() = role == "upper" || role == "lower"
    fun selectionKey(tag: Long) = "$tag:$role:${clip.id}"
}

// 旧版计划没有 single 字段，继续仅允许两条主样例。单选时仅发送获准的原片与理由。
internal data class VideoPlan(val pair: VideoPair, val permission: String, val single: VideoSample? = null) {
    val clips get() = single?.let { linkedMapOf(it.role to it.clip) }
        ?: linkedMapOf("upper" to pair.upper, "lower" to pair.lower)
    val suffix get() = single?.let { "-${it.role}-${sha256(it.clip.id)}" }.orEmpty()
    val label get() = single?.let { "${it.title} · ${it.clip.id}" } ?: "主样例对照"
    fun prompt() = single?.let { "${pair.definition}\n${it.title} · ${ThresholdBasis.prompt(it.clip.reason)}" } ?: pair.prompt()
}

internal data class VideoOption(
    val name: String, val plan: VideoPlan?, val error: String, val reusable: Set<String> = emptySet(),
    val additional: List<VideoSample> = emptyList(),
) {
    val samples get() = plan?.pair?.let {
        listOf(VideoSample("upper",it.upper), VideoSample("lower",it.lower)) + additional
    }.orEmpty()
    fun selected(keys: Set<String>): List<VideoPlan> {
        val base = plan ?: return emptyList()
        val chosen = samples.filter { it.selectionKey(base.pair.tag) in keys }
        val (main, extra) = chosen.partition { it.main }
        return (if (main.size == 2) listOf(base) else main.map { base.copy(single=it) }) +
            extra.map { base.copy(single=it) }
    }
}
internal data class VideoMode(val token: String, val limit: Int, val radius: Int = 1, val composite:Int=0) {
    val auto get() = token.isNotEmpty()
}

internal object VideoSettings {
    fun key(c: Context) = AppSettings.getAiConnections(c).first { it.service == AiService.OPENAI }.apiKey
    fun prefs(c: Context) = c.getSharedPreferences("threshold-video", Context.MODE_PRIVATE)
    @Synchronized fun install(c: Context): String {
        val f = File(c.noBackupFilesDir,"threshold-local")
        if (!f.isFile) f.writeText(UUID.randomUUID().toString())
        return f.readText()
    }
    fun permission(c: Context) = if (AppSettings.isAiSuggestionEnabled(c) && key(c).isNotBlank())
        sha256("shared-main-v1:" + install(c) + account(key(c)) + prefs(c).getString("epoch","")) else ""
    fun revoke(c: Context) {
        prefs(c).edit().remove("grant").putString("epoch", UUID.randomUUID().toString()).apply()
    }
    fun mode(c: Context): VideoMode {
        val p = prefs(c)
        val owner = permission(c)
        val enabled = owner.isNotEmpty() && p.getString("grant", null) == owner
        return VideoMode(if (enabled) p.getString("token",null).orEmpty() else "",
            p.getInt("limit",3).coerceIn(1,100),p.getInt("reviewRadius",1).coerceIn(0,2),
            p.getInt("composite",0).coerceIn(0,2))
    }
    fun set(c: Context, on: Boolean, limit: Int) {
        prefs(c).edit().putString("grant", if (on) permission(c) else "")
            .putString("token", UUID.randomUUID().toString()).putInt("limit",limit.coerceIn(1,100))
            .remove("reuse").apply()
    }
}

internal class ThresholdVideos(private val c: Context, private val db: AppDatabase) {
    private fun invalid(message: String): Nothing = throw VideoFailure(message)

    suspend fun file(id: String): File {
        val video = db.downloadedVideoDao().getByAwemeId(id) ?: invalid("找不到本地作品")
        // 门槛样例和复核对象均有独立授权，不使用历史参考案例的排除名单。
        if (video.mediaType != DownloadMediaType.VIDEO) invalid("作品不是视频")
        val f = DownloadedMediaFileManager.resolveFile(video.filePath)
        if (!f.isFile) invalid("本地视频不存在")
        if (!f.canRead() || f.length() <= 0) invalid("本地视频无法读取")
        if (!f.extension.equals("mp4",true)) invalid("仅支持 MP4 视频")
        if (f.length() > 512L*1024*1024) invalid("视频超过 512 MiB")
        return f
    }

    suspend fun clip(id: String, reason: String, fresh: Boolean = true): Clip {
        val f = file(id)
        val version = "${f.absolutePath}:${f.length()}:${f.lastModified()}"
        if (!fresh) synchronized(cache) { cache[version]?.let { return it.copy(id=id, reason=reason) } }
        val duration = MediaMetadataRetriever().let { reader ->
            try {
                reader.setDataSource(f.path)
                reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            } catch (_: Exception) { null } finally { reader.release() }
        } ?: invalid("无法读取视频时长")
        if (duration <= 1) invalid("时长不足")
        val value = Clip(id,reason,f.length(),OpenAiMedia.mp4(f).hash,duration)
        synchronized(cache) {
            // 样例超过百条后不要在每次日常分析时重复读取全部原片计算哈希。
            if (cache.size >= 2048 && version !in cache) cache.remove(cache.keys.first())
            cache[version] = value
        }
        return value
    }

    suspend fun pair(tag: Long, fresh: Boolean = true): VideoPair {
        val tags = db.tagDao().getAllEntities().filter { it.enableAi && !it.categoryOnly && it.id > 0 }
        val normal = if(CompositeScope.isGroup(tag)) tags.resolveGroup(tag) else tags.find { it.id == tag } ?: invalid("普通标签未启用")
        val modifier = tags.find { it.tagName == ThresholdComparison.MODIFIER } ?: invalid("夯标签未启用")
        val samples = db.tagThresholdDao().examples(tag) ?: invalid("尚未配置主样例")
        suspend fun side(title: String, id: String, reason: String): Clip {
            if (!CompositeScope.isGroup(tag) && normal.tagName !in db.videoTagDao().getTagsForVideo(id)) invalid("$title · 缺少「${normal.tagName}」标签")

            return try { clip(id, db.annotatedReason(tag,id,reason), fresh) }
            catch (e: VideoFailure) { invalid("$title · ${e.detail}") }
        }
        val upper = side("刚达标",samples.upperVideoId,samples.upperReason)
        val lower = side("略低",samples.lowerVideoId,samples.lowerReason)
        if (upper.hash == lower.hash || modifier == normal) invalid("两侧必须不同")
        return VideoPair(tag,normal.tagName,modifier.id,listOf(normal,modifier).joinToString("\n") {
            "${it.parentTagName} / ${it.tagName}：${it.description}"
        },upper,lower)
    }

    suspend fun matches(p: VideoPair, fresh: Boolean = false) = try { pair(p.tag,fresh) == p }
        catch (e: CancellationException) { throw e } catch (_: Exception) { false }

    suspend fun options(id: String) = withContext(Dispatchers.IO) {
        val manifest = db.aiPreferenceDao().run(id)?.let { PreferenceJson.decode<PreferenceManifest>(it.manifestJson) }
        if (manifest == null) return@withContext emptyList()
        options(manifest.excludedTagIds.orEmpty())
    }

    suspend fun options(excluded: Set<Long>, onlyTag: Long? = null) = withContext(Dispatchers.IO) {
        val names = db.tagDao().getAllEntities().withCompositeScopes().associate { it.id to it.tagName }
        val token = VideoSettings.permission(c)
        db.tagThresholdDao().allExamples().filter { onlyTag == null || it.tagId == onlyTag }.map { sample ->
            val name = names[sample.tagId] ?: "未知标签"
            try {
                if (token.isEmpty()) invalid("请启用 AI 并配置 OpenAI")
                val value = pair(sample.tagId)
                if (value.scope.any { it in excluded } || CompositeScope.lead(sample.tagId) in excluded) invalid("本次学习已排除该组合的标签")
                val key = VideoSettings.key(c)
                val extra = mutableListOf<VideoSample>()
                val errors = mutableListOf<String>()
                db.tagThresholdDao().references(sample.tagId).forEach { row ->
                    try {
                        extra += additional(value, row)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        errors += "${ThresholdVideoProtocol.titles[row.kind]} · ${row.videoId} · ${(e as? VideoFailure)?.detail ?: "视频不可读"}"
                    }
                }
                val hashes = setOf(value.upper.hash,value.lower.hash) + extra.map { it.clip.hash }
                val grant = UploadGrant(account(key),FileUse.THRESHOLD,hashes,false)
                val available = OpenAiAssets.get(c).vault.videoFiles(grant,key).keys
                VideoOption(name, VideoPlan(value,token), errors.joinToString("\n"), available, extra)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { VideoOption(name,null,(e as? VideoFailure)?.detail ?: "视频不可读") }
        }
    }

    suspend fun plan(id: String, selected: List<VideoPlan>) = withContext(Dispatchers.IO) {
        val dao = db.aiPreferenceDao()
        check(selected.all { valid(it) }) { "样例或授权已变化，请重新预览" }
        db.withTransaction {
            val run = checkNotNull(dao.run(id))
            check(run.status == "PLANNED")
            val manifest = checkNotNull(PreferenceJson.decode<PreferenceManifest>(run.manifestJson))
            check(manifest.cases.isNotEmpty() || selected.isNotEmpty()) { "请至少勾选一条门槛视频" }
            val scope = selected.flatMap { it.pair.scope }.toSet()
            check(scope.none { it in manifest.excludedTagIds.orEmpty() }) { "本次学习已排除该组合的标签" }
            // 图文计划中可能没有这两个标签。只为已勾选的组合补齐依赖，保留图文预览原有的指纹。
            val fingerprints = AiPreferenceCases.tagFingerprints(db.tagDao().getAllEntities()).filterKeys { it in scope }
            val threshold = db.tagThresholdDao()
            val references = selected.map { it.pair.tag }.distinct().associateWith { tag ->
                db.referenceHash(threshold.examples(tag), threshold.references(tag))
            }
            val confirmed = manifest.copy(tags = fingerprints + manifest.tags,
                thresholdReferenceHashes = references + manifest.thresholdReferenceHashes.orEmpty())
            db.thresholdVideoDao().unplan(id)
            selected.forEach {
                val input = PreferenceJson.encode(it)
                dao.saveNode(AiPreferenceNodeEntity("$id-video-${it.pair.tag}${it.suffix}", id,"THRESHOLD_VIDEO",
                    PreferenceJson.hash(input),input,"[]","PENDING",null,null))
            }
            dao.saveRun(run.copy(plannedNodeCount = dao.nodeCount(id), manifestJson = PreferenceJson.encode(confirmed)))
        }
    }

    private suspend fun additional(pair: VideoPair, row: TagThresholdLearningExample, fresh: Boolean = true): VideoSample {
        if (row.tagId != pair.tag || !CompositeScope.isGroup(pair.tag) && pair.name !in db.videoTagDao().getTagsForVideo(row.videoId))
            invalid("缺少普通标签")
        return VideoSample(row.kind,clip(row.videoId,db.annotatedReason(pair.tag,row.videoId,row.reason),fresh))
    }

    suspend fun sample(pair: VideoPair, id: String, fresh: Boolean = false,
                       references: Map<String,TagThresholdLearningExample>? = null): VideoSample? {
        if (id == pair.upper.id) return VideoSample("upper",pair.upper)
        if (id == pair.lower.id) return VideoSample("lower",pair.lower)
        val row = if (references != null) references[id] ?: return null
            else db.tagThresholdDao().references(pair.tag).singleOrNull { it.videoId == id } ?: return null
        return additional(pair,row,fresh)
    }

    suspend fun matches(plan: VideoPlan, fresh: Boolean = false): Boolean {
        if (!matches(plan.pair,fresh)) return false
        val single = plan.single ?: return true
        return try { sample(plan.pair,single.clip.id,fresh) == single }
        catch (e: CancellationException) { throw e } catch (_: Exception) { false }
    }

    suspend fun valid(p: VideoPlan) = p.permission.isNotBlank() && p.permission == VideoSettings.permission(c) && matches(p,true)

    suspend fun request(plan: VideoPlan, current: Clip?, extra: String, usage: (OpenAiUsage) -> Unit,
        transfer: (String) -> Unit = {}, checkActive: suspend () -> Boolean): VideoFinding = withContext(Dispatchers.IO) {
        ThresholdVideoCleanup.serial.withLock {
            val vault = OpenAiAssets.get(c).vault
            val key = VideoSettings.key(c)
            require(current == null || plan.single == null)
            val clips = plan.clips
            if (current != null) clips["current"] = current
            if (clips.values.distinctBy { it.hash }.size != clips.size) invalid("视频重复")
            val grants = mutableListOf<UploadGrant>()
            val refs = linkedMapOf<String,String>()
            suspend fun allowed(): Boolean {
                currentCoroutineContext().ensureActive()
                return key.isNotEmpty() && VideoSettings.permission(c) == plan.permission &&
                    matches(plan) && checkActive()
            }
            try {
                if (!valid(plan) || !allowed()) invalid("授权或来源已变化")
                for ((role,clip) in clips) {
                    val grant = videoGrant(key,role,clip)
                    val media = OpenAiMedia.mp4(file(clip.id),grant.use)
                    if (media.hash != clip.hash) invalid("视频内容已变化")
                    if (grant.temporary) grants += grant
                    val before = android.os.SystemClock.elapsedRealtime()
                    val existing = vault.videoFiles(grant,key)[clip.hash]
                    vault.sync(key,grant,listOf(media)) { allowed() }
                    refs[role] = vault.videoFiles(grant,key)[clip.hash] ?: invalid("视频上传失败或授权已撤销")
                    val elapsed = android.os.SystemClock.elapsedRealtime()-before
                    transfer("${ThresholdVideoProtocol.titles[role]} · " +
                        (if (existing == refs[role]) "复用" else "上传 ${clip.bytes} B") + " · $elapsed ms")
                }
                if (!allowed()) invalid("授权或来源已变化")
                val result = ThresholdVideoProtocol.request(key,refs,clips.mapValues { it.value.duration },
                    plan.prompt()+"\n"+extra,usage)
                if (!allowed() || !valid(plan)) invalid("授权或来源已变化")
                result
            } finally {
                try {
                    grants.forEach { vault.releaseTemporary(it,key) }
                } finally { ThresholdVideoCleanup.refresh() }
            }
        }
    }

    suspend fun learned(id: String?): Map<VideoPlan,VideoFinding> {
        if (id == null) return emptyMap()
        return db.thresholdVideoDao().nodes(id).filter { it.status == "SUCCEEDED" }.mapNotNull { node ->
            val plan = PreferenceJson.decode<VideoPlan>(node.inputJson) ?: return@mapNotNull null
            val finding = node.outputJson?.let { PreferenceJson.decode<VideoFinding>(it) } ?: return@mapNotNull null
            plan to finding
        }.toMap()
    }

    companion object {
        fun videoGrant(key: String, role: String, clip: Clip): UploadGrant {
            require(role in ThresholdVideoProtocol.titles)
            val temporary = role == ThresholdVideoProtocol.CURRENT
            return UploadGrant(account(key),if (temporary) FileUse.COMPARISON else FileUse.THRESHOLD,
                setOf(clip.hash),temporary,if (temporary) null else clip.id)
        }

        private val cache = LinkedHashMap<String,Clip>(128,0.75f,true)
    }
}

internal fun VideoFinding.describe() = (observations?.entries?.joinToString("\n") { (role,text) ->
    "客观观察 · ${ThresholdVideoProtocol.titles[role]}\n$text"
}?.let { "$it\n当时的审美判断 · $rule" } ?: "历史结论（含当时判断） · $rule") + "\n" + evidence.entries.joinToString(" · ") { (role,ms) ->
    "${ThresholdVideoProtocol.titles[role]} ${ms.joinToString()} ms"
}
