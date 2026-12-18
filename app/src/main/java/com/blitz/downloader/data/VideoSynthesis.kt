package com.blitz.downloader.data

import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.AiPreferenceNodeEntity
import com.blitz.downloader.llm.PreferenceLearningRequest
import com.blitz.downloader.llm.providers.ThresholdVideoProtocol
import com.blitz.downloader.llm.providers.VideoFinding
import com.blitz.downloader.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** 只引用原始节点，避免把视频、推荐帧、授权或上一次综合结果再作为模型输入。 */
internal data class VideoBasis(val node: String, val plan: VideoPlan, val edit: String? = null,
    val historical: Boolean = false, val revised: Boolean = false)

// 只在提取可复用依据时排除理由。已生成的综合规则仍需逐字匹配当前标定。
internal fun VideoPlan.rebind(now: VideoPair, sample: VideoSample?): VideoPlan? {
    if (pair.copy(upper=now.upper,lower=now.lower) != now) return null
    if (single == null) {
        if (pair.upper.copy(reason=now.upper.reason) != now.upper ||
            pair.lower.copy(reason=now.lower.reason) != now.lower) return null
        return copy(pair=now)
    }
    if (sample == null || single.role != sample.role ||
        single.clip.copy(reason=sample.clip.reason) != sample.clip) return null
    return copy(pair=now,single=sample)
}

// 单条学习只发送标签定义和该条理由，不依赖另一条主样例。对照学习必须两侧都匹配。
internal fun VideoPlan.matchesBasis(pairNow: VideoPair, sampleNow: VideoSample?): Boolean {
    if (single == null) return pair == pairNow
    return single == sampleNow && pair.copy(upper=pairNow.upper,lower=pairNow.lower) == pairNow
}
internal data class SynthesisPlan(val sources: List<VideoBasis>, val common: String) {
    val ids get() = sources.flatMap { it.plan.clips.values }.map { it.id }.distinct()
    val roles get() = sources.flatMap { it.plan.clips.keys }.toSet()
    val counts get() = sources.flatMap { it.plan.clips.entries }.distinctBy { it.value.id }
        .groupingBy { ThresholdVideoProtocol.titles.getValue(it.key) }.eachCount()
        .entries.joinToString(" · ") { "${it.key} ${it.value}" }

    fun request(results: List<VideoFinding>): PreferenceLearningRequest {
        require(results.size == sources.size)
        val pair = sources.first().plan.pair
        val input = mapOf("ordinaryTagId" to pair.tag, "modifierTagId" to pair.modifier,
            "definition" to pair.definition, "commonRules" to common,
            "sources" to sources.mapIndexed { i, basis ->
                val result = results[i]
                val facts = result.observations
                mapOf("sourceNodeId" to "S${i+1}",
                    "reasons" to basis.plan.clips.map { (role,clip) -> "${ThresholdVideoProtocol.titles.getValue(role)} · ${ThresholdBasis.describe(clip.reason)}" },
                    "observations" to facts, "historicalConclusion" to result.rule.takeIf { facts == null },
                    "judgmentChanged" to basis.revised, "humanEdit" to basis.edit)
            })
        return PreferenceLearningRequest(PreferenceJson.encode(input), merging = true, videoSynthesis = true)
    }

    fun checked(rules: List<PreferenceRule>, partial: Boolean = false): PreferenceRule? {
        val rule = rules.singleOrNull() ?: return null
        val expected = sources.indices.map { "S${it+1}" }.toSet()
        if (rule.scopeKey != sources.first().plan.pair.key || rule.sourceNodeIds.toSet() != expected ||
            rule.representativeCaseIds.isNotEmpty() || rule.criteria.isBlank()) return null
        return rule.copy(sourceNodeIds = sources.map { it.node }, representativeCaseIds = ids,
            insufficientEvidence = rule.insufficientEvidence || (!partial && !roles.containsAll(listOf("upper","lower"))))
    }

    companion object {
        // 先放本次任务，历史节点从新到旧。成对对照和单侧观察有重叠时保留仍有独有证据的对照。
        fun select(ordered: List<VideoBasis>): List<VideoBasis> {
            val seen = mutableSetOf<String>()
            return ordered.distinctBy { it.plan.slot() }.filter { basis ->
                seen.addAll(basis.plan.clips.values.map { it.id })
            }
        }
    }
}

internal class VideoSynthesis(private val repo: AiPreferenceRepository) {
    private val dao = repo.dao
    private val videos = repo.videos
    fun common() = AppSettings.getCommonThresholdRules(repo.appContext).orEmpty()

    suspend fun available(options: List<VideoOption>): Map<Long,List<VideoBasis>> {
        val current = options.mapNotNull { option -> option.plan?.let { it.pair.tag to option } }.toMap()
        if (current.isEmpty()) return emptyMap()
        val active = dao.activeProfiles()
        val edits = active.mapNotNull { profile ->
            val unit = repo.manifest(profile.manifestJson)?.unit ?: return@mapNotNull null
            if (unit.kind != StudyKind.VIDEO || unit.synthesis) return@mapNotNull null
            unit.slot to repo.overrides(profile)
        }.toMap()
        val rows = repo.db.thresholdVideoDao().learned().first()
        return rows.mapNotNull { node ->
            val plan = PreferenceJson.decode<VideoPlan>(node.inputJson) ?: return@mapNotNull null
            val option = current[plan.pair.tag] ?: return@mapNotNull null
            val single = plan.single
            val currentPlan = plan.rebind(checkNotNull(option.plan).pair,
                single?.let { old -> option.samples.find { it.role == old.role && it.clip.id == old.clip.id } }) ?: return@mapNotNull null
            val edit = edits[plan.slot()]?.get(plan.pair.key)
            if (edit?.enabled == false) return@mapNotNull null
            val finding = finding(node,currentPlan) ?: return@mapNotNull null
            val changed = plan.clips != currentPlan.clips
            VideoBasis(node.nodeId,currentPlan,edit?.body.takeUnless { changed },finding.observations == null,changed)
        }.groupBy { it.plan.pair.tag }.mapValues { SynthesisPlan.select(it.value) }
    }

    private fun finding(node: AiPreferenceNodeEntity, plan: VideoPlan): VideoFinding? {
        if (node.stage != "THRESHOLD_VIDEO" || node.status != "SUCCEEDED" ||
            node.inputHash != PreferenceJson.hash(node.inputJson) ||
            PreferenceJson.decode<VideoPlan>(node.inputJson)?.rebind(plan.pair,plan.single) != plan) return null
        return node.outputJson?.let { PreferenceJson.decode<VideoFinding>(it) }?.takeIf { f ->
            f.rule.isNotBlank() && (f.observations == null ||
                (f.observations.keys == plan.clips.keys && f.observations.values.all { it.isNotBlank() }))
        }
    }

    suspend fun load(run: String?): SynthesisPlan? {
        val node = dao.node("${run ?: return null}-synthesis") ?: return null
        if (node.stage != "VIDEO_SYNTHESIS" || node.inputHash != PreferenceJson.hash(node.inputJson)) return null
        return PreferenceJson.decode<SynthesisPlan>(node.inputJson)?.takeIf { it.sources.isNotEmpty() }
    }

    suspend fun results(plan: SynthesisPlan): List<VideoFinding>? = plan.sources.map { basis ->
        finding(dao.node(basis.node) ?: return null,basis.plan) ?: return null
    }

    suspend fun valid(plan: SynthesisPlan, tag: Long?, fresh: Boolean, currentId: String? = null): Boolean {
        if (tag == null || plan.common != common() || currentId in plan.ids) return false
        return try {
            val pair = videos.pair(tag,fresh)
            val refs = repo.db.tagThresholdDao().references(tag).associateBy { it.videoId }
            plan.sources.all { basis ->
                val single = basis.plan.single
                basis.plan.matchesBasis(pair,single?.let { videos.sample(pair,it.clip.id,fresh,refs) })
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
    }
}
