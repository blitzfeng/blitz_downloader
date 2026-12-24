package com.blitz.downloader.data

import com.blitz.downloader.model.ThresholdBasis
import androidx.room.withTransaction
import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.PreferenceLearningRequest
import com.blitz.downloader.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/** 版本号用于本地追溯。模型只接收本组文字和两个短来源编号。 */
internal data class FusionInput(
    val tag: Long, val modifier: Long, val definition: String, val common: String,
    val upper: String, val lower: String, val pictures: Long, val video: Long,
    val pictureText: String, val videoText: String,
) {
    val scope get() = listOf(tag,modifier).sorted()
    val sources get() = listOf("pictures:$pictures","video:$video")
    val hash get() = PreferenceJson.hash(PreferenceJson.encode(this))
    fun request(reports: Map<String,AestheticAnalysis> = emptyMap()) = PreferenceLearningRequest(PreferenceJson.encode(linkedMapOf(
        "ordinaryTagId" to tag, "modifierTagId" to modifier, "definition" to definition,
        "commonRules" to common, "刚达标" to ThresholdBasis.describe(upper), "略低" to ThresholdBasis.describe(lower),
        "P" to pictureText, "V" to videoText, "sourceAnalysis" to reports.takeIf { it.isNotEmpty() }
    )),merging=true,thresholdFusion=true,commonRules=common,
        evidenceLabels=mapOf("P" to "图文","V" to "视频综合"),
        explicitSources=if (listOf(upper,lower).any { ThresholdBasis.mode(it) == ThresholdBasis.SPECIFIC }) setOf("P","V")
            else reports.filterValues { report -> report.inferences.any { it.level == "explicit" } }.keys)

    fun checked(rules: List<PreferenceRule>): PreferenceRule? {
        val rule = rules.singleOrNull() ?: return null
        if (rule.scope != "threshold" || rule.tagIds != scope || rule.criteria.isBlank() ||
            rule.sourceNodeIds.toSet() != setOf("P","V") || rule.representativeCaseIds.isNotEmpty()) return null
        return rule.copy(sourceNodeIds=sources)
    }

    fun matches(p: Long?, v: Long?, pText: String?, vText: String?, conditions: String) =
        pictures == p && video == v && pictureText == pText && videoText == vText && common == conditions
}

internal data class FusionOption(val input: FusionInput, val existing: Long?, val model: String?, val owner: String)

internal class ThresholdFusion(private val repo: AiPreferenceRepository) {
    private val db = repo.db
    private val dao = repo.dao
    private val synthesis = VideoSynthesis(repo)

    suspend fun load(run: String?): FusionInput? {
        val node = dao.node("${run ?: return null}-fusion") ?: return null
        if (node.stage != "THRESHOLD_FUSION" || node.inputHash != PreferenceJson.hash(node.inputJson)) return null
        return PreferenceJson.decode<FusionInput>(node.inputJson)
    }

    /** 直接核对现有规则。这里不构造图文学习计划，没有解码图片或上传文件的步骤。 */
    private suspend fun inputs(tag: Long?, fresh: Boolean): List<FusionInput> {
        val active = repo.compatibleProfiles(db.tagDao().getAllEntities())
        val photos = active.filter { it.second.unit == null || it.second.unit?.kind == StudyKind.PICTURES }
        if (photos.isEmpty()) return emptyList()
        return active.mapNotNull { (video, manifest) ->
            val unit = manifest.unit?.takeIf { it.synthesis } ?: return@mapNotNull null
            val id = unit.tag ?: return@mapNotNull null
            if (tag != null && id != tag) return@mapNotNull null
            val (picture, source) = photos.firstOrNull { it.second.owns("pictures:$id") } ?: return@mapNotNull null
            if (source.thresholdReferenceHashes?.get(id) == null) return@mapNotNull null
            val rule = repo.rules(video).singleOrNull() ?: return@mapNotNull null
            val edit = repo.overrides(video)[rule.scopeKey]
            if (edit?.enabled == false) return@mapNotNull null
            val text = repo.thresholdRules(repo.rules(picture),repo.overrides(picture),source)[rule.tagIds]
                ?: return@mapNotNull null
            val plan = synthesis.load(video.runId) ?: return@mapNotNull null
            if (!synthesis.valid(plan,id,fresh) || synthesis.results(plan) == null) return@mapNotNull null
            val pair = repo.videos.pair(id,false)
            if (rule.tagIds != pair.scope) return@mapNotNull null
            FusionInput(id,pair.modifier,pair.definition,plan.common,pair.upper.reason,pair.lower.reason,
                picture.version,video.version,text,edit?.body ?: rule.body)
        }
    }

    suspend fun valid(input: FusionInput) = inputs(input.tag,true).singleOrNull() == input

    suspend fun options(): Map<Long,FusionOption> = withContext(Dispatchers.IO) {
        val model = repo.providers().firstOrNull { it.providerId == "openai" }?.modelId
        val owner = VideoSettings.permission(repo.appContext)
        val existing = dao.usableProfiles().filter {
            repo.manifest(it.manifestJson)?.unit?.kind == StudyKind.FUSION
        }.sortedWith(compareBy<AiPreferenceRuleProfileEntity> {
            when (it.status) { "ACTIVE" -> 0; "DRAFT" -> 1; else -> 2 }
        }.thenByDescending { it.version }).mapNotNull { row ->
            load(row.runId)?.let { it to row.version }
        }.distinctBy { it.first }.toMap()
        inputs(null,false).associate { input ->
            input.tag to FusionOption(input,existing[input],model,owner)
        }
    }

    suspend fun enqueue(option: FusionOption): String = withContext(Dispatchers.IO) {
        val input = option.input
        val model = checkNotNull(option.model) { "请配置 OpenAI" }
        check(option.owner.isNotEmpty() && option.owner == VideoSettings.permission(repo.appContext) &&
            repo.providers().any { it.providerId == "openai" && it.modelId == model }) { "OpenAI 配置已改变，请刷新" }
        db.withTransaction {
            check(valid(input)) { "规则或样例已变化，请刷新后重试" }
            check(dao.usableProfiles().none {
                repo.manifest(it.manifestJson)?.unit?.kind == StudyKind.FUSION && load(it.runId) == input }) {
                "已有相同来源的融合版本，请直接查看"
            }
            check(dao.resumableRuns().none { it.status in setOf("QUEUED","RUNNING","MERGING") &&
                repo.manifest(it.manifestJson)?.unit?.kind == StudyKind.FUSION && load(it.runId) == input }) {
                "本组已在融合队列中"
            }
            val tags = db.tagDao().getAllEntities().withCompositeScopes()
            val name = tags.first { it.id == input.tag }.tagName
            val id = UUID.randomUUID().toString()
            val unit = StudyUnit(StudyKind.FUSION,id,"fusion:${input.tag}","融合规则 · $name × 夯",input.tag,owner=option.owner)
            val manifest = PreferenceManifest(emptyList(),AiPreferenceCases.tagFingerprints(tags).filterKeys { it in input.scope },
                PreferenceLearningPolicy.VERSION,unit=unit,tracksThresholdCases=false)
            val now = System.currentTimeMillis()
            dao.saveRun(AiPreferenceRunEntity(id,"QUEUED",PreferenceJson.encode(manifest),manifest.strategyVersion,
                PreferenceJson.encode(listOf(PreferenceProvider("openai",model))),1,0,0,null,now,now))
            dao.saveNode(AiPreferenceNodeEntity("$id-fusion",id,"THRESHOLD_FUSION",input.hash,
                PreferenceJson.encode(input),"[]","PENDING",null,null))
            id
        }
    }
}
