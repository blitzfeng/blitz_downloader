package com.blitz.downloader.data

import com.blitz.downloader.data.db.AiPreferenceRuleProfileEntity
import com.blitz.downloader.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class RuleUpdate(
    val tag: Long, val name: String, val key: String, val pictureSource: Long?,
    val previousRun: String?, val ready: Boolean, val missing: List<String>,
)

/** 不创建视频学习节点。旧观察仅用于生成新草稿，不延长旧规则的有效期。 */
internal class RuleUpdates(private val repo: AiPreferenceRepository) {
    private val dao = repo.dao
    private val db = repo.db

    suspend fun existing(key: String): String? {
        val pending = dao.resumableRuns().firstOrNull {
            repo.manifest(it.manifestJson)?.unit?.updateKey == key && it.status != "PLANNED"
        }
        if (pending != null) return pending.runId
        val fusion = ThresholdFusion(repo)
        for (row in dao.usableProfiles()) {
            val unit = repo.manifest(row.manifestJson)?.unit ?: continue
            if (unit.kind != StudyKind.FUSION || unit.updateKey != key || row.status == "ARCHIVED") continue
            val input = fusion.load(row.runId) ?: continue
            // 人工修改过其中一份来源时，已过期的融合草稿不能挡住再次预览。
            if (sources(unit) == input) return row.runId
        }
        return null
    }

    suspend fun preview(tag: Long, excluded: Set<Long>): StudyPreview = withContext(Dispatchers.IO) {
        val plan = StudyPlanner(repo).preview(setOf(StudyKind.PICTURES,StudyKind.VIDEO),excluded,true,tag)
        val row = plan.pictures.singleOrNull()
        val option = plan.videos.singleOrNull()
        val sources = plan.existing[tag].orEmpty()
        val videos = SynthesisPlan(sources,plan.common)
        val name = row?.name ?: option?.name ?: "当前标签"
        val missing = option?.samples.orEmpty().filter { it.clip.id !in videos.ids }
            .map { "${it.title} · ${it.clip.id.takeLast(6)}" }
        val ready = row != null && option?.plan != null && plan.pictureModel != null &&
            videos.roles.containsAll(listOf("upper","lower"))
        val key = PreferenceJson.hash(PreferenceJson.encode(listOf("contrast-v1",tag,row?.hash,row?.reference,plan.pictureModel,
            row?.owner,plan.common,sources.map { listOf(it.node,it.edit,it.plan.clips) })))
        val previous = if (ready) existing(key) else null
        // 只复用真正看过同一批静态画面的节点，避免连续重写时把模型推测反复当成观察。
        val photo = if (row == null) null else dao.usableProfiles().sortedByDescending { it.version }.firstOrNull { profile ->
            val manifest = repo.manifest(profile.manifestJson)
            val unit = manifest?.unit
            profile.runId != null && unit?.kind == StudyKind.PICTURES && unit.tag == tag && unit.pictureSource == null &&
                unit.visualHash == row.visualHash && unit.owner == row.owner &&
                repo.cases.compatible(checkNotNull(manifest),db.tagDao().getAllEntities()) &&
                repo.rules(profile).singleOrNull()?.let { !it.insufficientEvidence &&
                    repo.overrides(profile)[it.scopeKey]?.enabled != false } == true
        }
        plan.copy(update=RuleUpdate(tag,name,key,photo?.version,previous,ready,missing))
    }

    // 仅允许同一批次生成的原始两份草稿作为输入，拒绝借用先前已启用的版本。
    suspend fun sources(unit: StudyUnit): FusionInput? {
        val tag = unit.tag ?: return null
        if (unit.updateKey == null) return null
        val rows = dao.usableProfiles().filter {
            val other = repo.manifest(it.manifestJson)?.unit
            other?.batch == unit.batch && other.tag == tag && other.updateKey == unit.updateKey &&
                it.status in setOf("DRAFT","ACTIVE")
        }
        val p = rows.singleOrNull { repo.manifest(it.manifestJson)?.unit?.kind == StudyKind.PICTURES } ?: return null
        val v = rows.singleOrNull { repo.manifest(it.manifestJson)?.unit?.synthesis == true } ?: return null
        val synthesis = VideoSynthesis(repo)
        val plan = synthesis.load(v.runId) ?: return null
        if (!synthesis.valid(plan,tag,false) || synthesis.results(plan) == null) return null
        val pair = repo.videos.pair(tag,false)
        val threshold = db.tagThresholdDao()
        val hash = db.referenceHash(threshold.examples(tag),threshold.references(tag))
        if (repo.manifest(p.manifestJson)?.thresholdReferenceHashes?.get(tag) != hash) return null
        fun body(profile: AiPreferenceRuleProfileEntity): String? {
            val rule = repo.rules(profile).singleOrNull() ?: return null
            val edit = repo.overrides(profile)[rule.scopeKey]
            if (rule.scopeKey != pair.key || edit?.enabled == false ||
                (rule.insufficientEvidence && edit?.reviewed != true)) return null
            return edit?.body ?: rule.body
        }
        return FusionInput(tag,pair.modifier,pair.definition,plan.common,pair.upper.reason,pair.lower.reason,
            p.version,v.version,body(p) ?: return null,body(v) ?: return null)
    }
}
