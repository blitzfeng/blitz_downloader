package com.blitz.downloader.data

import androidx.room.withTransaction
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.llm.PreferenceLearningRequest
import com.blitz.downloader.llm.providers.ThresholdVideoProtocol
import com.blitz.downloader.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

internal fun PreferenceManifest.owns(slot: String) =
    unit?.let { it.slot == slot } ?: (slot !in replacedSlots.orEmpty())

internal fun VideoPlan.slot() = "video:${pair.tag}:${single?.selectionKey(pair.tag) ?: "pair"}"

internal data class StudyPreview(
    val id: String, val kinds: Set<StudyKind>, val excluded: Set<Long>,
    val history: PreferencePlanPreview?, val pictures: List<PictureOption>, val videos: List<VideoOption>,
    val warnings: List<String>, val pictureModel: PreferenceProvider?,
    val existing: Map<Long,List<VideoBasis>> = emptyMap(),
    val mergeOnly: Boolean = false,
    val common: String = "",
    val update: RuleUpdate? = null,
    val corrections:Map<Long,Map<Long,String>> = emptyMap(),
)

internal data class PictureOption(val tag: Long, val name: String, val count: Int, val hash: String,
    val reference: String, val modifier: Long, val roles: String, val owner: String, val batches: Int = 1, val visualHash: String = "")

internal data class PictureBatch(val ids: Set<String>, val hash: String, val visualHash: String)
internal data class PictureStudy(val option: PictureOption, val batches: List<PictureBatch>, val single: PictureLesson?)

// 每批都有两侧主图。按稳定顺序分配其余位置，不把所有 JPEG 同时留在内存中。
internal fun pictureGroups(samples: ThresholdSupplements, excellent: List<String>, multi: Boolean): List<Set<String>> {
    val ids = samples.balanced().map { it.value.videoId } + excellent
    return ids.chunked(if (multi) 8 else 4).map { it.toSet() }.ifEmpty { listOf(emptySet()) }
}

internal const val VIDEO_BATCH = 6
internal fun mergeCalls(size: Int): Int {
    var remaining = size
    var calls = 0
    while (remaining > 1) {
        val width = PreferenceLearningPolicy.MAX_CHILDREN
        calls += remaining / width + if (remaining % width > 1) 1 else 0
        remaining = (remaining + width - 1) / width
    }
    return calls
}

internal fun videoCalls(size: Int): Int {
    val batches = (size + VIDEO_BATCH - 1) / VIDEO_BATCH
    return batches + mergeCalls(batches)
}

internal data class PictureLesson(val option: PictureOption, val input: String,
    val images: List<Pair<String,ImagePart>>, val reasons: Map<String,String>,
    val common: String = "", val explicit: Set<String> = emptySet()) {
    private val labels get() = reasons.mapValues { (id,role) -> role.substringBefore(" · ") + " · " + id.takeLast(6) }
    private val samples get() = reasons.keys.associateWith { setOf(it) }
    fun request(node: String, previous: String? = null) = if (previous == null)
        PreferenceLearningRequest("sourceNodeId=$node\n$input", images, thresholdImages = true,
            evidenceLabels=labels,commonRules=common,explicitSources=explicit,sampleKeys=samples)
    else PreferenceLearningRequest("sourceNodeId=$node\n$input\n旧图文结论（仅复用可辨认的静态线索）：$previous",
        pictureCalibration = true,evidenceLabels=labels,commonRules=common,explicitSources=explicit,sampleKeys=samples)
}

internal class StudyPlanner(private val repo: AiPreferenceRepository) {
    private val db = repo.db
    private val c = repo.appContext
    private val dao = repo.dao

    // 在本机重建同组的门槛图，不从历史案例补图，也不把二进制或文件 ID 写进版本清单。
    suspend fun pictureStudy(tag: Long): PictureStudy {
        val refs = db.tagThresholdDao().references(tag)
        val chunks = pictureGroups(refs.toSupplements(), refs.filter { it.kind == TagThresholdLearningExample.EXCELLENT }
            .map { it.videoId }, VideoSettings.prefs(c).getBoolean("multi", true))
        val batches = mutableListOf<PictureBatch>()
        val ids = mutableSetOf<String>()
        var first: PictureLesson? = null
        var count = 0
        for (chunk in chunks) {
            val lesson = lesson(tag, chunk)
            if (first == null) first = lesson
            check(first.option.reference == lesson.option.reference) { "样例已变化，请重新预览" }
            if (chunks.size > 1 && lesson.reasons.size == 2) continue
            ids += lesson.reasons.keys
            count += lesson.option.count
            batches += PictureBatch(chunk, lesson.option.hash,lesson.option.visualHash)
        }
        val base = checkNotNull(first)
        if (batches.isEmpty()) {
            batches += PictureBatch(chunks.first(),base.option.hash,base.option.visualHash)
            ids += base.reasons.keys
            count = base.option.count
        }
        val hash = batches.singleOrNull()?.hash ?: PreferenceJson.hash(PreferenceJson.encode(batches.map { it.hash }))
        val skipped = refs.size + 2 - ids.size
        val roles = if (chunks.size == 1) base.option.roles else "主样例 2 条，补充和优秀 ${ids.size - 2} 条，主图随批次重复"
        return PictureStudy(base.option.copy(hash=hash, count=count, batches=batches.size,
            visualHash=PreferenceJson.hash(PreferenceJson.encode(batches.map { it.visualHash })),
            roles=roles + if (skipped > 0) " · ${skipped} 条无可用图，已跳过" else ""),
            batches,base.takeIf { batches.size == 1 && it.option.hash == hash })
    }

    suspend fun lesson(tag: Long, idsToLearn: Set<String>): PictureLesson {
        val tags = db.tagDao().getAllEntities().filter { it.enableAi && !it.categoryOnly && it.id > 0 }
        val normal = if(CompositeScope.isGroup(tag)) tags.resolveGroup(tag) else checkNotNull(tags.find { it.id == tag }) { "普通标签未启用" }
        val modifier = checkNotNull(tags.find { it.tagName == ThresholdComparison.MODIFIER }) { "夯标签未启用" }
        val threshold = db.tagThresholdDao()
        val pair = checkNotNull(threshold.examples(tag)) { "缺少主样例" }

        val refs = threshold.references(tag)
        val base = TagThresholdSuggestionLoader(c,db).load("", tags, null, openAi = true, learningIds = idsToLearn, composite=CompositeScope.isGroup(tag), learningScope=tag)
        val group = checkNotNull(OpenAiThresholdFrames.enhance(c,db,base,null).singleOrNull()) {
            "主样例缺少有效门槛图，请检查两侧原片、标签或指定图片"
        }
        val reasons = buildMap {
            put(pair.upperVideoId, "刚达标 · ${ThresholdBasis.evidence(group.upperReason)}")
            put(pair.lowerVideoId, "略低 · ${ThresholdBasis.evidence(group.lowerReason)}")
            group.supplements.forEach { row -> put(checkNotNull(row.frame.source), "${row.label} · ${ThresholdBasis.evidence(row.reason)}") }
        }
        val frames = group.labelledFrames()
        val ids = frames.map { checkNotNull(it.second.source) }.distinct()
        check(pair.upperVideoId in ids && pair.lowerVideoId in ids && pair.upperVideoId != pair.lowerVideoId)
        val evidence = ids.associateWith { reasons.getValue(it) }
        val common = AppSettings.getCommonThresholdRules(c).orEmpty()
        val input = PreferenceJson.encode(mapOf(
            "ordinaryTagId" to normal.id, "modifierTagId" to modifier.id,
            "tags" to listOf(normal,modifier).map { listOf(it.id,it.parentTagName,it.tagName,it.description) },
            "commonRules" to common,
            "samples" to evidence,
        ))
        val images = frames.map { (label,frame) -> "$label · 案例 ${frame.source}" to frame }
        val visuals = PreferenceJson.encode(images.map { (label,img) -> listOf(label,img.jpegBytes.digest()) })
        val hash = PreferenceJson.hash(input + visuals)
        val option = PictureOption(tag,normal.tagName,images.size,hash,db.referenceHash(pair,refs),
            modifier.id, evidence.values.map { it.substringBefore(" · ") }.joinToString("、"), VideoSettings.permission(c),visualHash=PreferenceJson.hash(visuals))
        val explicit = buildSet {
            fun addReason(id: String, reason: String) {
                if (ThresholdBasis.mode(reason) == ThresholdBasis.SPECIFIC) add(id)
            }
            addReason(pair.upperVideoId,group.upperReason)
            addReason(pair.lowerVideoId,group.lowerReason)
            group.supplements.forEach { addReason(checkNotNull(it.frame.source),it.reason) }
        }
        return PictureLesson(option,input,images,evidence,common,explicit)
    }

    // 与图文学习共用手选、已采纳推荐和本地自动图的筛选与预算。未学习的补充样例不参与。
    internal suspend fun visualLesson(tag: Long, plan: SynthesisPlan): Pair<VisualPlan,List<Pair<String,ImagePart>>> {
        check(plan.sources.all { it.plan.pair.tag == tag } && plan.roles.containsAll(listOf("upper","lower"))) {
            "视觉增强需要刚达标和略低两侧主样例的学习结果"
        }
        val pair = plan.sources.first().plan.pair
        val lesson = lesson(tag,plan.ids.toSet())
        val option = lesson.option
        val ids = lesson.images.map { it.second.source }
        check(pair.upper.id in ids && pair.lower.id in ids && ids.all { it in plan.ids }) {
            "两侧门槛图与已有学习依据不匹配，请重新预览"
        }
        check(option.owner.isNotEmpty() && plan.sources.all { it.plan.permission == option.owner }) {
            "OpenAI 授权已变化，请重新预览"
        }
        val images = lesson.images.map { (title,image) ->
            val index = plan.sources.indexOfFirst { source -> source.plan.clips.values.any { it.id == image.source } }
            val label = title.substringBeforeLast(" · 案例 ")
            val caption = if (plan.sources.size <= VIDEO_BATCH) "S${index+1} · $label"
                else "$label · ${lesson.reasons.getValue(checkNotNull(image.source))}"
            caption to image
        }
        val labels = lesson.images.map { (title,img) -> title.substringBeforeLast(" · 案例 ") + " · " + img.source.orEmpty().takeLast(6) }
        return VisualPlan(option.hash,labels,option.owner) to images
    }

    suspend fun previewVisual(preview: StudyPreview, tags: Set<Long>): VisualPreview = withContext(Dispatchers.IO) {
        check(preview.mergeOnly && preview.update == null)
        val plans = mutableMapOf<Long,VisualPlan>()
        val errors = mutableMapOf<Long,String>()
        for (tag in tags) {
            val input = SynthesisPlan(preview.existing.getValue(tag),preview.common)
            try {
                plans[tag] = visualLesson(tag,input).first
            } catch (e: CancellationException) { throw e }
            catch (e: IllegalStateException) { errors[tag] = e.message ?: "缺少可用门槛图" }
            catch (_: Exception) { errors[tag] = "门槛图不可用，请检查原片和选图或改用文字提炼" }
        }
        VisualPreview(plans,errors)
    }

    suspend fun preview(kinds: Set<StudyKind>, excluded: Set<Long>, mergeOnly: Boolean = false,
                        onlyTag: Long? = null): StudyPreview = withContext(Dispatchers.IO) {
        check(kinds.isNotEmpty()) { "请至少选择一类学习" }
        val batch = UUID.randomUUID().toString()
        val models = repo.providers().map { PreferenceProvider(it.providerId,it.modelId) }
        val warnings = mutableListOf<String>()
        val history = if (StudyKind.HISTORY in kinds) try {
            repo.createPlan(models,excluded,StudyUnit(StudyKind.HISTORY,batch,"history","普通偏好学习"))
        } catch (e: CancellationException) { throw e }
        catch (e: IllegalStateException) { warnings += "普通偏好 · ${e.message}"; null } else null
        val openAi = models.find { it.providerId == "openai" }
        val pictures = mutableListOf<PictureOption>()
        if (StudyKind.PICTURES in kinds) {
            if (openAi == null || VideoSettings.permission(c).isEmpty()) warnings += "门槛图文需要启用 OpenAI"
            else {
                val tags = db.tagDao().getAllEntities()
                val modifier = tags.find { it.tagName == ThresholdComparison.MODIFIER }
                for (pair in db.tagThresholdDao().allExamples()) {
                    if ((onlyTag != null && pair.tagId != onlyTag) || pair.tagId in excluded || CompositeScope.lead(pair.tagId) in excluded || modifier?.id in excluded) continue
                    val name = tags.withCompositeScopes().find { it.id == pair.tagId }?.tagName ?: "未知标签"
                    try { pictures += pictureStudy(pair.tagId).option }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { warnings += "$name · 请检查两侧标签及门槛图，或重新指定图片" }
                }
                if (pictures.isEmpty()) warnings += "本次范围内没有可用的门槛图文组合"
            }
        }
        val videos = if (StudyKind.VIDEO in kinds) repo.videos.options(excluded,onlyTag) else emptyList()
        if (StudyKind.VIDEO in kinds && videos.isEmpty()) warnings += "请先配置夯门槛主样例"
        val synthesis = VideoSynthesis(repo)
        val existing = synthesis.available(videos)
        if (mergeOnly && existing.isEmpty()) warnings += "暂无可综合的有效视频结果，请检查样例、排除范围和已有学习记录。"
        if (videos.isNotEmpty() && openAi == null) warnings += "综合提炼需要配置可用的 OpenAI 模型"
        StudyPreview(batch,kinds,excluded,history,pictures,videos,warnings,openAi,existing,mergeOnly,synthesis.common(),
            corrections=pictures.filter { CompositeScope.isGroup(it.tag) }.associate { it.tag to db.corrections(excluded,it.tag) })
    }

    suspend fun confirm(preview: StudyPreview, pictures: Set<Long>, selected: List<VideoPlan>,
                        synthesize: Set<Long> = selected.map { it.pair.tag }.toSet(), feedback:Set<Long> = emptySet(),
                        visuals: Map<Long,VisualPlan>? = null): List<String> =
        withContext(Dispatchers.IO) {
            val update = preview.update
            if (update != null) {
                check(preview.history == null && preview.mergeOnly && selected.isEmpty() &&
                    pictures == setOf(update.tag) && synthesize == pictures && update.ready) { "请检查本次更新的来源" }
                check(update.previousRun == null) { "本次更新已有任务，请查看学习记录" }
            }
            val chosenFeedback=preview.corrections.filterKeys { it in pictures }
                .mapValues { (_,lines) -> lines.filterKeys { it in feedback } }
            for ((scope,lines) in chosenFeedback) if(lines.isNotEmpty()) {
                val current=db.corrections(preview.excluded,scope)
                check(lines.all { current[it.key]==it.value }) { "人工反馈已变化，请重新预览" }
                check(lines.values.sumOf { it.length }<=4000) { "反馈文字较多，请分批选用（每批最多 4000 字）" }
            }
            val chosen = preview.pictures.filter { it.tag in pictures }
            check(chosen.size == pictures.size)
            val options = preview.videos.flatMap { option ->
                listOfNotNull(option.plan) + option.samples.map { checkNotNull(option.plan).copy(single = it) }
            }
            check(selected.distinctBy { it.slot() }.size == selected.size &&
                selected.all { it in options && repo.videos.valid(it) }) { "样例或授权已变化，请重新预览" }
            check(chosen.all { it.owner == VideoSettings.permission(c) }) { "图片授权已变化，请重新预览" }
            check(!preview.mergeOnly || selected.isEmpty())
            val chosenTags = selected.map { it.pair.tag }.toSet()
            check(if (preview.mergeOnly) preview.existing.keys.containsAll(synthesize) else synthesize == chosenTags)
            val synthesis = VideoSynthesis(repo)
            if (synthesize.isNotEmpty()) {
                check(preview.pictureModel?.providerId == "openai" && preview.common == synthesis.common()) { "OpenAI 配置或通用规则已变化，请重新预览" }
                val available = synthesis.available(preview.videos)
                check(synthesize.all { available[it] == preview.existing[it] }) { "学习依据已变化，请重新预览" }
            }
            if (visuals != null) {
                check(preview.mergeOnly && update == null && synthesize.isNotEmpty() && visuals.keys == synthesize &&
                    previewVisual(preview,synthesize).plans == visuals) { "增强图片或授权已变化，请重新预览" }
            }
            val ids = mutableListOf<String>()
            val pending = mutableListOf<VideoBasis>()
            val now = System.currentTimeMillis()
            db.withTransaction {
                if (update != null) {
                    check(RuleUpdates(repo).existing(update.key) == null) { "本次更新已有任务，请查看学习记录" }
                    val tag = update.tag
                    val threshold = db.tagThresholdDao()
                    check(db.referenceHash(threshold.examples(tag),threshold.references(tag)) == chosen.single().reference &&
                        synthesis.valid(SynthesisPlan(preview.existing.getValue(tag),preview.common),tag,true)) {
                        "来源已变化，请重新预览"
                    }
                }
                preview.history?.let { plan ->
                    val run = checkNotNull(dao.run(plan.id))
                    check(run.status == "PLANNED")
                    dao.saveRun(run.copy(status = "QUEUED"))
                    ids += plan.id
                }
                val fingerprints = AiPreferenceCases.tagFingerprints(db.tagDao().getAllEntities())
                val profiles = dao.activeProfiles()
                suspend fun add(unit: StudyUnit, scope: List<Long>, provider: PreferenceProvider,
                                reference: String?, video: VideoPlan? = null, summary: SynthesisPlan? = null) {
                    check(scope.none { it in preview.excluded || CompositeScope.lead(it) in preview.excluded } && scope.all { it in fingerprints }) { "标签已变化，请重新预览" }
                    val old = profiles.firstOrNull { repo.manifest(it.manifestJson)?.unit?.slot == unit.slot }
                    // 新综合结果须展示完整新稿，旧版人工编辑仍留在原版本中供核对。
                    val inherited = if (unit.synthesis || update != null) emptyMap() else old?.let(repo::overrides).orEmpty()
                    val manifest = PreferenceManifest(emptyList(),fingerprints.filterKeys { it in scope },
                        PreferenceLearningPolicy.VERSION, inherited,
                        tracksThresholdCases = false, thresholdReferenceHashes = if (reference == null) null
                            else mapOf(checkNotNull(unit.tag) to reference), videoOnly = unit.kind == StudyKind.VIDEO, unit = unit)
                    val id = UUID.randomUUID().toString()
                    dao.saveRun(AiPreferenceRunEntity(id,"QUEUED",PreferenceJson.encode(manifest),
                        PreferenceLearningPolicy.VERSION,PreferenceJson.encode(listOf(provider)),1,0,0,null,now,now))
                    val (input,suffix,stage) = when {
                        unit.kind == StudyKind.FUSION -> Triple(unit.batch,"fusion","WAIT_FOR_SOURCES")
                        summary != null -> Triple(PreferenceJson.encode(summary),"synthesis","VIDEO_SYNTHESIS")
                        video != null -> Triple(PreferenceJson.encode(video),"video-${video.pair.tag}${video.suffix}","THRESHOLD_VIDEO")
                        else -> Triple(checkNotNull(unit.pictureHash),"pictures","PICTURES")
                    }
                    if (video != null) pending += VideoBasis("$id-$suffix",video,inherited[video.pair.key]?.body)
                    dao.saveNode(AiPreferenceNodeEntity("$id-$suffix",id,stage,
                        PreferenceJson.hash(input),input,"[]","PENDING",null,null))
                    ids += id
                }
                for (p in chosen) add(StudyUnit(StudyKind.PICTURES,preview.id,"pictures:${p.tag}",
                    "门槛图文 · ${p.name} × 夯",p.tag,p.hash,p.owner,visualHash=p.visualHash,
                    pictureSource=update?.pictureSource,updateKey=update?.key,
                    corrections=chosenFeedback[p.tag]?.takeIf { it.isNotEmpty() }),listOf(p.tag,p.modifier),
                    checkNotNull(preview.pictureModel),p.reference)
                for (v in selected) add(StudyUnit(StudyKind.VIDEO,preview.id,v.slot(),
                    "视频依据 · ${v.pair.name} · ${v.single?.let { it.title + " · " + it.clip.id.takeLast(6) } ?: "主样例对照"}",v.pair.tag,evidenceOnly = true),
                    v.pair.scope,PreferenceProvider("openai",ThresholdVideoProtocol.MODEL),null,v)
                for (tag in synthesize.sorted()) {
                    val sources = SynthesisPlan.select(pending.filter { it.plan.pair.tag == tag } + preview.existing[tag].orEmpty())
                    val current = checkNotNull(preview.videos.firstOrNull { it.plan?.pair?.tag == tag }?.plan)
                    val pair = current.pair
                    val permission = current.permission
                    check(permission.isNotEmpty() && permission == VideoSettings.permission(c)) { "OpenAI 授权已变化，请重新预览" }
                    add(StudyUnit(StudyKind.VIDEO,preview.id,"video-summary:$tag","视频综合规则 · ${pair.name} × 夯" + if (visuals != null) " · 视觉增强" else "",
                        tag,owner=permission,synthesis=true,updateKey=update?.key),pair.scope,checkNotNull(preview.pictureModel),null,
                        summary = SynthesisPlan(sources,preview.common,visuals?.get(tag)))
                    if (update != null) add(StudyUnit(StudyKind.FUSION,preview.id,"fusion:$tag",
                        "一键更新 · ${pair.name} × 夯 · 融合",tag,owner=permission,updateKey=update.key),
                        pair.scope,checkNotNull(preview.pictureModel),chosen.single().reference)
                }
                check(ids.isNotEmpty()) { "请至少选择一项可用资料" }
            }
            ids
        }
}
