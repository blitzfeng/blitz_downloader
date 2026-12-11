package com.blitz.downloader.data

import android.content.Context
import androidx.room.withTransaction
import com.blitz.downloader.config.AiService
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.AiPreferenceNodeEntity
import com.blitz.downloader.data.db.AiPreferenceRuleProfileEntity
import com.blitz.downloader.data.db.AiPreferenceRunEntity
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.llm.LlmProvider
import com.blitz.downloader.llm.MultimodalEvidenceSample
import com.blitz.downloader.llm.providers.GeminiProvider
import com.blitz.downloader.llm.providers.OpenAiProvider
import com.blitz.downloader.model.*
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class PreferenceOverview(val cases: Int, val positive: Int, val negative: Int,
    val sources: Map<PreferenceSource, Int>, val photos: Int, val pending: Int, val activeVersion: Long?)
data class PreferencePlanPreview(val id: String, val cases: Int, val images: Int, val leaves: Int,
    val mergeEstimate: Long, val providers: List<PreferenceProvider>, val excludedTagNames: List<String> = emptyList())
data class PreferenceSourceReview(
    val desc: String, val imagePath: String?, val decisions: List<PreferenceDecision>,
    val thresholdDecisions: List<com.blitz.downloader.model.ThresholdPreferenceDecision> = emptyList(),
)

data class PreferenceReview(val profile: AiPreferenceRuleProfileEntity, val rules: List<PreferenceRule>,
    val overrides: Map<String, PreferenceRuleOverride>, val coverage: Map<String, PreferenceRuleCoverage>,
    val tagNames: Map<Long, String>, val excludedTagCount: Int = 0,
    val staleThresholdKeys: Set<String> = emptySet(), val canCheckLegacyRecovery: Boolean = false)

internal data class PreferenceContext(val version: Long, val text: String, val selected: List<String>,
    val omitted: List<String>, val examples: List<MultimodalEvidenceSample>,
    val thresholdRules: Map<List<Long>, String> = emptyMap(), val thresholdReferenceHashes: Map<Long, String> = emptyMap())

class AiPreferenceRepository internal constructor(
    context: Context,
    internal val db: AppDatabase,
    private val configuredProviders: (() -> List<LlmProvider>)?,
) {
    constructor(context: Context, db: AppDatabase = AppDatabase.getInstance(context)) : this(context, db, null)

    internal val dao = db.aiPreferenceDao()
    internal val cases = AiPreferenceCases(db)
    internal val versionSources = PreferenceVersionSources(db, cases)
    private val appContext = context.applicationContext

    fun observeRuns() = dao.observeRuns()
    internal suspend fun hasUncertainNode(runId: String): Boolean = dao.hasUncertainNode(runId)
    fun observeProfiles() = dao.observeProfiles()
    internal fun providers(): List<LlmProvider> {
        configuredProviders?.let { return it() }
        if (!AppSettings.isAiSuggestionEnabled(appContext)) return emptyList()
        return AppSettings.getAiConnections(appContext).filter { it.validationError == null }
            .map { if (it.service == AiService.OPENAI) OpenAiProvider(it) else GeminiProvider(it) }
    }

    fun serviceConfigured(): Boolean = providers().isNotEmpty()

    internal suspend fun compatibleLegacySummary(): String? = dao.legacySummary()

    suspend fun overview(): PreferenceOverview = withContext(Dispatchers.IO) {
        val tags = db.tagDao().getAllEntities()
        val visible = cases.all(tags)
        val active = compatibleActive(tags)
        val last = dao.lastActivated()?.let { manifest(it.manifestJson) }
        val previous = last?.cases.orEmpty().associateBy { it.id }
        val previousExcluded = last?.excludedTagIds.orEmpty()
        val decisions = visible.flatMap { it.decisions }
        PreferenceOverview(
            visible.size, decisions.count { it.source.isHuman && it.judgment == PreferenceJudgment.POSITIVE } +
                visible.sumOf { it.thresholdDecisions.orEmpty().count { sample -> sample.positive } },
            decisions.count { it.source.isHuman && it.judgment == PreferenceJudgment.NEGATIVE } +
                visible.sumOf { it.thresholdDecisions.orEmpty().count { sample -> !sample.positive } },
            decisions.groupingBy { it.source }.eachCount(), visible.count { it.evidence != null },
            visible.count { it.inLearningScope(previousExcluded) != null && previous[it.id] != it.stamp() },
            active?.first?.version,
        )
    }

    suspend fun learningTags(): List<TagEntity> = withContext(Dispatchers.IO) {
        db.withTransaction {
            VideoTagRepository(appContext, db).backfillTagIds()
            db.tagDao().getAllEntities().filter { it.id > 0 }
        }
    }

    suspend fun createPlan(excludedTagIds: Set<Long> = emptySet()): PreferencePlanPreview =
        createPlan(providers().map { PreferenceProvider(it.providerId, it.modelId) }, excludedTagIds)

    internal suspend fun createPlan(
        plan: List<PreferenceProvider>, excludedTagIds: Set<Long> = emptySet(),
    ): PreferencePlanPreview = withContext(Dispatchers.IO) {
        check(plan.isNotEmpty()) { "请启用 AI 并配置可用服务" }
        val (inputs, old) = db.withTransaction {
            VideoTagRepository(appContext, db).backfillTagIds()
            val tags = db.tagDao().getAllEntities()
            Triple(tags, cases.all(tags), versionSources.thresholdReferences()) to dao.lastActivated()
        }
        val (tags, samples, references) = inputs
        check(samples.isNotEmpty()) { "请先审核建议或手动纠正标签" }
        val excludedTags = tags.filter { it.id in excludedTagIds }
        val excluded = excludedTags.map { it.id }.toSortedSet()
        val scopedCases = samples.mapNotNull { original -> original.inLearningScope(excluded)?.let { original to it } }
        check(scopedCases.isNotEmpty()) { "当前筛选范围没有可学习的判断，请调整排除标签" }
        val plannedOverrides = old?.let { overrides(it) }.orEmpty().filterKeys { key ->
            key.substringAfter(':').split(',').mapNotNull(String::toLongOrNull).none { it in excluded }
        }
        val overrides = plannedOverrides.mapNotNull { (key, value) ->
            value.body?.takeIf { value.enabled }?.let { key to it }
        }.toMap()
        val leaves = PreferenceLearningPlanner.leaves(scopedCases.map { it.second }, tags, overrides, excluded).map { leaf ->
            leaf.copy(photos = leaf.photos.mapNotNull { photo ->
                val hash = AiPreferenceCases.fileFingerprint(photo.path)
                if (hash != null && PreferenceLearningPlanner.loadPhoto(photo) != null) photo.copy(fingerprint = hash) else null
            })
        }
        val id = UUID.randomUUID().toString()
        val usedIds = leaves.flatMap { it.tags }.map { it.id }.toSet() +
            overrides.keys.flatMap { it.substringAfter(':').split(',').mapNotNull(String::toLongOrNull) }
        // 续跑仍校验原始记录，发送给模型的案例只包含本次学习范围内的标签。
        val manifest = PreferenceManifest(scopedCases.map { it.first.stamp() },
            AiPreferenceCases.tagFingerprints(tags).filterKeys { it in usedIds }, PreferenceLearningPolicy.VERSION,
            plannedOverrides, tracksThresholdCases = true, excludedTagIds = excluded.takeIf { it.isNotEmpty() },
            thresholdReferenceHashes = references.filterKeys { it in usedIds })
        val now = System.currentTimeMillis()
        db.withTransaction {
            dao.saveRun(AiPreferenceRunEntity(id, "PLANNED", PreferenceJson.encode(manifest),
                PreferenceLearningPolicy.VERSION, PreferenceJson.encode(plan), leaves.size, 0, 0, null, now, now))
            leaves.forEachIndexed { index, leaf ->
                val input = PreferenceJson.encode(leaf)
                dao.saveNode(AiPreferenceNodeEntity(
                    "$id-leaf-${index.toString().padStart(6, '0')}", id, "LEAF",
                    PreferenceJson.hash(input), input, "[]", "PENDING", null, null,
                ))
            }
        }
        PreferencePlanPreview(id, scopedCases.size, leaves.sumOf { it.photos.size }, leaves.size,
            ((leaves.size - 1).coerceAtLeast(0).toLong() * maxOf(1, usedIds.size)), plan, excludedTags.map { it.tagName })
    }

    suspend fun recoverInterrupted() = db.withTransaction {
        dao.interruptRuns()
        dao.interruptNodes()
    }

    suspend fun review(version: Long): PreferenceReview? {
        val profile = dao.profile(version) ?: return null
        val names = db.tagDao().getAllEntities().associate { it.id to it.tagName }
        val manifest = manifest(profile.manifestJson)
        val rules = rules(profile).map { it.withReadableTagNames(names) }
        return PreferenceReview(profile, rules, overrides(profile),
            PreferenceJson.decode<Map<String, PreferenceRuleCoverage>>(profile.coverageJson).orEmpty(), names,
            manifest?.excludedTagIds.orEmpty().size, versionSources.staleThresholdKeys(manifest, rules),
            profile.status == "INVALID" && profile.runId != null && manifest?.tracksThresholdCases == true && manifest.ordinaryCaseHashes == null)
    }

    suspend fun recoverThresholdOnlyVersion(version: Long): Boolean = withContext(Dispatchers.IO) {
        db.withTransaction {
            val profile = dao.profile(version) ?: return@withTransaction false
            val snapshot = manifest(profile.manifestJson) ?: return@withTransaction false
            if (profile.status != "INVALID" || snapshot.tracksThresholdCases != true || snapshot.ordinaryCaseHashes != null) return@withTransaction false
            val checked = versionSources.check(profile.runId, snapshot, db.tagDao().getAllEntities()) ?: return@withTransaction false
            if (!checked.changedLegacyThresholds) return@withTransaction false
            val status = if (profile.activatedAtMillis == null) "DRAFT" else "ARCHIVED"
            dao.saveProfile(profile.copy(status = status, manifestJson = PreferenceJson.encode(checked.manifest)))
            true
        }
    }

    suspend fun sourceDetails(ids: List<String>): Map<String, PreferenceSourceReview> = withContext(Dispatchers.IO) {
        val tags = db.tagDao().getAllEntities()
        ids.mapNotNull { id -> cases.get(id, tags)?.let { source ->
            id to PreferenceSourceReview(source.desc, source.evidence?.let { AiPreferenceCases.resolve(it).path },
                source.decisions, source.thresholdDecisions.orEmpty())
        } }.toMap()
    }

    suspend fun copyAsDraft(version: Long): Long = db.withTransaction {
        val active = checkNotNull(dao.active()?.takeIf { it.version == version }) {
            "启用版本已变更，请打开当前启用版本复制"
        }
        dao.saveProfile(active.copy(
            version = 0,
            status = "DRAFT",
            createdAtMillis = System.currentTimeMillis(),
            activatedAtMillis = null,
        ))
    }

    suspend fun deleteArchived(version: Long): Boolean = dao.deleteArchived(version) == 1

    suspend fun editRule(version: Long, key: String, override: PreferenceRuleOverride) = db.withTransaction {
        val profile = checkNotNull(dao.profile(version))
        check(profile.status == "DRAFT") { "仅可编辑规则草稿" }
        check(rules(profile).any { it.scopeKey == key }) { "规则不存在" }
        val updated = override.copy(text = override.text?.trim()?.takeIf { it.isNotEmpty() && override.content == null })
        require(updated.content?.criteria?.isNotBlank() != false) { "请填写判断标准" }
        val body = updated.body
        require(body == null || body.codePointCount(0, body.length) <= PreferenceLearningPolicy.MAX_RULE_LENGTH) {
            "判断标准与各项条件合计最多 ${PreferenceLearningPolicy.MAX_RULE_LENGTH} 字"
        }
        dao.saveProfile(profile.copy(overridesJson = PreferenceJson.encode(
            overrides(profile) + (key to updated),
        )))
    }

    suspend fun activate(version: Long): Boolean = withContext(Dispatchers.IO) {
        db.withTransaction {
            val profile = dao.profile(version) ?: return@withTransaction false
            if (profile.status !in setOf("DRAFT", "ARCHIVED", "ACTIVE")) return@withTransaction false
            val compatible = checkProfile(profile, db.tagDao().getAllEntities())
            if (compatible == null) {
                dao.saveProfile(profile.copy(status = "INVALID"))
                return@withTransaction false
            }
            val overrides = overrides(profile)
            val rules = rules(profile)
            val stale = versionSources.staleThresholdKeys(compatible, rules)
            val enabled = rules.filter { it.scopeKey !in stale && overrides[it.scopeKey]?.enabled != false }
            if (enabled.isEmpty() || enabled.any { it.insufficientEvidence && overrides[it.scopeKey]?.reviewed != true }) return@withTransaction false
            dao.archiveActive()
            dao.saveProfile(profile.copy(status = "ACTIVE", activatedAtMillis = System.currentTimeMillis(),
                manifestJson = PreferenceJson.encode(compatible)))
            true
        }
    }

    private suspend fun compatibleActive(tags: List<TagEntity>): Pair<AiPreferenceRuleProfileEntity, PreferenceManifest>? = db.withTransaction {
        val active = dao.active() ?: return@withTransaction null
        val manifest = manifest(active.manifestJson)
        val checked = manifest?.let { versionSources.check(active.runId, it, tags) }
        if (checked != null) {
            if (manifest != checked.manifest) dao.saveProfile(active.copy(manifestJson = PreferenceJson.encode(checked.manifest)))
            return@withTransaction active to checked.manifest
        }
        dao.saveProfile(active.copy(status = "INVALID"))
        null
    }

    internal suspend fun context(currentId: String, tags: List<TagEntity>, existing: Set<String>,
        frequent: Set<String>, selecting: () -> Unit = {}): PreferenceContext? = withContext(Dispatchers.IO) {
        val (profile, manifest) = compatibleActive(db.tagDao().getAllEntities()) ?: return@withContext null
        val candidates = tags.filter { it.enableAi && it.id > 0 }.associateBy { it.id }
        val overrides = overrides(profile)
        val allRules = rules(profile)
        val coverage = PreferenceJson.decode<Map<String, PreferenceRuleCoverage>>(profile.coverageJson).orEmpty()
        val excludedTagIds = manifest.excludedTagIds.orEmpty()
        val preferred = tags.filter { it.tagName in existing }.flatMap { listOf(it.tagName, it.parentTagName) }.toSet()
        val author = tags.filter { it.tagName in frequent }.flatMap { listOf(it.tagName, it.parentTagName) }.toSet()
        selecting()
        PreferenceContextSelector.select(profile.version, currentId, allRules.filter { it.scope != "threshold" },
            overrides, coverage, candidates, preferred, author) { cases.get(it, tags)?.inLearningScope(excludedTagIds) }
            .copy(thresholdRules = thresholdRules(allRules, overrides, manifest),
                thresholdReferenceHashes = manifest.thresholdReferenceHashes.orEmpty())
    }

    internal suspend fun thresholdRule(ordinaryTagId: Long, modifierTagId: Long): String? = withContext(Dispatchers.IO) {
        val (profile, manifest) = compatibleActive(db.tagDao().getAllEntities()) ?: return@withContext null
        thresholdRules(rules(profile), overrides(profile), manifest)[listOf(ordinaryTagId, modifierTagId).sorted()]
    }

    private suspend fun thresholdRules(rules: List<PreferenceRule>, overrides: Map<String, PreferenceRuleOverride>,
        manifest: PreferenceManifest): Map<List<Long>, String> {
        val stale = versionSources.staleThresholdKeys(manifest, rules)
        return rules.filter { it.scope == "threshold" && it.scopeKey !in stale && overrides[it.scopeKey]?.enabled != false }
            .associate { it.tagIds to (overrides[it.scopeKey]?.body ?: it.body) }
    }

    private suspend fun checkProfile(profile: AiPreferenceRuleProfileEntity, tags: List<TagEntity>): PreferenceManifest? =
        manifest(profile.manifestJson)?.let { versionSources.check(profile.runId, it, tags)?.manifest }

    internal fun manifest(text: String): PreferenceManifest? = PreferenceJson.decode<PreferenceManifest>(text)?.let {
        runCatching { it.takeIf { value -> value.strategyVersion == PreferenceLearningPolicy.VERSION &&
            value.cases.isNotEmpty() && value.tags.isNotEmpty() } }.getOrNull()
    }

    private fun rules(profile: AiPreferenceRuleProfileEntity): List<PreferenceRule> =
        PreferenceJson.decode<List<PreferenceRule>>(profile.rulesJson).orEmpty()

    internal fun overrides(profile: AiPreferenceRuleProfileEntity): Map<String, PreferenceRuleOverride> =
        PreferenceJson.decode<Map<String, PreferenceRuleOverride>>(profile.overridesJson).orEmpty()
}
