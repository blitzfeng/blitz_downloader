package com.blitz.downloader.data

import com.blitz.downloader.model.ThresholdBasis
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
    val sources: Map<PreferenceSource, Int>, val photos: Int, val pending: Int, val activeVersion: Long?,
    val hasVideoSamples: Boolean = false)
data class PreferencePlanPreview(val id: String, val cases: Int, val images: Int, val leaves: Int,
    val mergeEstimate: Long, val providers: List<PreferenceProvider>, val excludedTagNames: List<String> = emptyList())
data class PreferenceSourceReview(
    val desc: String, val imagePath: String?, val decisions: List<PreferenceDecision>,
    val thresholdDecisions: List<com.blitz.downloader.model.ThresholdPreferenceDecision> = emptyList(),
)

data class PreferenceReview(val profile: AiPreferenceRuleProfileEntity, val rules: List<PreferenceRule>,
    val overrides: Map<String, PreferenceRuleOverride>, val coverage: Map<String, PreferenceRuleCoverage>,
    val tagNames: Map<Long, String>, val excludedTagCount: Int = 0,
    val staleThresholdKeys: Set<String> = emptySet(), val canCheckLegacyRecovery: Boolean = false,
    val videoDetails: Map<String,String> = emptyMap(), val videoCounts: String? = null,
    val fusionSources: Map<Long,String> = emptyMap())

internal data class PreferenceContext(val version: Long, val text: String, val selected: List<String>,
    val omitted: List<String>, val examples: List<MultimodalEvidenceSample>,
    val thresholdRules: Map<List<Long>, String> = emptyMap(), val thresholdReferenceHashes: Map<Long, String> = emptyMap(),
    val omissions: Map<String,String> = emptyMap(), val videoRules: Map<List<Long>,String> = emptyMap(),
    val fusedRules: Map<List<Long>,String> = emptyMap(), val compositeVersions: Map<Long,List<Long>> = emptyMap())

class AiPreferenceRepository internal constructor(
    context: Context,
    internal val db: AppDatabase,
    private val configuredProviders: (() -> List<LlmProvider>)?,
) {
    constructor(context: Context, db: AppDatabase = AppDatabase.getInstance(context)) : this(context, db, null)

    internal val dao = db.aiPreferenceDao()
    internal val cases = AiPreferenceCases(db)
    internal val versionSources = PreferenceVersionSources(db, cases)
    internal val appContext = context.applicationContext

    internal val videos = ThresholdVideos(appContext,db)
    fun observeRuns() = dao.observeRuns()
    internal suspend fun hasUncertainNode(runId: String): Boolean = dao.hasUncertainNode(runId)
    fun observeProfiles() = dao.observeProfiles()
    internal fun providers(): List<LlmProvider> {
        configuredProviders?.let { return it() }
        if (!AppSettings.isAiSuggestionEnabled(appContext)) return emptyList()
        return AppSettings.getAiConnections(appContext).filter { it.validationError == null }
            .map { if (it.service == AiService.OPENAI) OpenAiProvider(it, files = OpenAiAssets.get(appContext)) else GeminiProvider(it) }
    }

    fun serviceConfigured(): Boolean = providers().isNotEmpty()

    internal suspend fun compatibleLegacySummary(): String? = dao.legacySummary()

    suspend fun overview(): PreferenceOverview = withContext(Dispatchers.IO) {
        val tags = db.tagDao().getAllEntities()
        val visible = cases.all(tags).filter { it.decisions.isNotEmpty() }
        val active = compatibleProfiles(tags)
        val last = active.firstOrNull { it.second.owns("history") }?.second
        val previous = last?.cases.orEmpty().associateBy { it.id }
        val previousExcluded = last?.excludedTagIds.orEmpty()
        val decisions = visible.flatMap { it.decisions }
        PreferenceOverview(
            visible.size, decisions.count { it.source.isHuman && it.judgment == PreferenceJudgment.POSITIVE },
            decisions.count { it.source.isHuman && it.judgment == PreferenceJudgment.NEGATIVE },
            decisions.groupingBy { it.source }.eachCount(), visible.count { it.evidence != null },
            // 旧版合并任务的指纹包含门槛判断，新版普通偏好只比较普通来源。
            visible.count { it.ordinary()?.inLearningScope(previousExcluded) != null &&
                previous[it.id] != it.stamp(includeThreshold = last?.tracksThresholdCases == true) },
            active.firstOrNull()?.first?.version, VideoSettings.permission(appContext).isNotEmpty() && db.tagThresholdDao().allExamples().isNotEmpty(),
        )
    }

    suspend fun learningTags(): List<TagEntity> = withContext(Dispatchers.IO) {
        db.withTransaction {
            VideoTagRepository(appContext, db).backfillTagIds()
            db.tagDao().getAllEntities().filter { it.id > 0 }
        }
    }

    suspend fun createPlan(excludedTagIds: Set<Long> = emptySet()): PreferencePlanPreview =
        createPlan(providers().map { PreferenceProvider(it.providerId, it.modelId) }, excludedTagIds,
            StudyUnit(StudyKind.HISTORY,UUID.randomUUID().toString(),"history","普通偏好学习"))

    internal suspend fun createPlan(
        plan: List<PreferenceProvider>, excludedTagIds: Set<Long> = emptySet(), history: StudyUnit? = null,
    ): PreferencePlanPreview = withContext(Dispatchers.IO) {
        check(plan.isNotEmpty()) { "请启用 AI 并配置可用服务" }
        val (inputs, old) = db.withTransaction {
            VideoTagRepository(appContext, db).backfillTagIds()
            val tags = db.tagDao().getAllEntities()
            if (history != null) {
                val previous = dao.activeProfiles().firstOrNull { manifest(it.manifestJson)?.owns("history") == true }
                Triple(tags, cases.all(tags).mapNotNull { it.ordinary() }, emptyMap<Long,String>()) to previous
            } else Triple(tags, cases.all(tags), versionSources.thresholdReferences()) to dao.lastActivated()
        }
        val (tags, samples, references) = inputs
        val excludedTags = tags.filter { it.id in excludedTagIds }
        val excluded = excludedTags.map { it.id }.toSortedSet()
        val scopedCases = samples.mapNotNull { original -> original.inLearningScope(excluded)?.let { original to it } }
        val videoOnly = scopedCases.isEmpty()
        if (history != null) check(!videoOnly) { "没有符合本次筛选的普通偏好案例" }
        if (videoOnly) {
            val available = tags.filter { it.enableAi && !it.categoryOnly && it.id > 0 && it.id !in excluded }
            check(VideoSettings.permission(appContext).isNotEmpty() &&
                available.any { it.tagName == ThresholdComparison.MODIFIER } &&
                db.tagThresholdDao().allExamples().any { pair -> available.any { it.id == pair.tagId } }) {
                if (samples.isEmpty()) "请先审核建议、手动纠正标签或配置夯门槛视频" else "当前筛选范围没有可学习的判断，请调整排除标签"
            }
        }
        val plannedOverrides = old?.let { overrides(it) }.orEmpty().filterKeys { key ->
            (history == null || !key.startsWith("threshold:")) &&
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
        val manifest = PreferenceManifest(scopedCases.map { it.first.stamp(includeThreshold = history == null) },
            AiPreferenceCases.tagFingerprints(tags).filterKeys { it in usedIds }, PreferenceLearningPolicy.VERSION,
            plannedOverrides, unit = history, tracksThresholdCases = history == null, excludedTagIds = excluded.takeIf { it.isNotEmpty() },
            thresholdReferenceHashes = references.filterKeys { it in usedIds }, videoOnly = true.takeIf { videoOnly })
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
        dao.stopQueue()
        dao.interruptRuns()
        dao.interruptNodes()
    }

    suspend fun review(version: Long): PreferenceReview? {
        val profile = dao.profile(version) ?: return null
        val names = db.tagDao().getAllEntities().withCompositeScopes().associate { it.id to it.tagName }
        val manifest = manifest(profile.manifestJson)
        val rules = rules(profile).map { it.withReadableTagNames(names) }
        val synthesis = VideoSynthesis(this)
        val combined = manifest?.unit?.synthesis == true
        val input = if (combined) synthesis.load(profile.runId) else null
        val fusion = ThresholdFusion(this)
        val isFusion = manifest?.unit?.kind == StudyKind.FUSION
        val joined = if (isFusion) fusion.load(profile.runId) else null
        val valid = if (isFusion) joined != null && withContext(Dispatchers.IO) {
            val unit = manifest?.unit
            if (unit?.updateKey != null && profile.status == "DRAFT")
                RuleUpdates(this@AiPreferenceRepository).sources(unit) == joined
            else fusion.valid(joined)
        }
        else !combined || (input != null && withContext(Dispatchers.IO) {
            synthesis.valid(input,manifest?.unit?.tag,true) && synthesis.results(input) != null
        })
        val details = withContext(Dispatchers.IO) {
            if (input != null) {
                val findings = synthesis.results(input)
                val text = input.sources.mapIndexed { index,basis ->
                    val reasons = basis.plan.clips.entries.joinToString("\n") { (role,clip) ->
                        "${com.blitz.downloader.llm.providers.ThresholdVideoProtocol.titles[role]} · ${clip.id} · ${ThresholdBasis.describe(clip.reason)}"
                    }
                    listOfNotNull(if (basis.revised) "已复用观察 · 按当前判断重新综合" else null,
                        "S${index+1} · $reasons",findings?.get(index)?.describe(),basis.edit?.let { "人工修订 · $it" }).joinToString("\n")
                }.joinToString("\n\n")
                return@withContext mapOf(input.sources.first().plan.pair.key to text)
            }
            val metrics = profile.runId?.let { db.thresholdVideoDao().nodes(it) }.orEmpty()
            videos.learned(profile.runId).entries.groupBy { it.key.pair.key }.mapValues { (_, results) ->
                results.map { (plan,result) ->
                    val status = if (videos.matches(plan,true)) "OpenAI 视频补充" else "视频来源已变化，补充已停用"
                    val info = metrics.find { it.nodeId.endsWith("-video-${plan.pair.tag}${plan.suffix}") }?.diagnosticsJson.orEmpty()
                    "$status · ${plan.label}\n${result.describe()}\n$info"
                }.joinToString("\n\n")
            }
        }
        return PreferenceReview(profile, rules, overrides(profile),
            PreferenceJson.decode<Map<String, PreferenceRuleCoverage>>(profile.coverageJson).orEmpty(), names,
            manifest?.excludedTagIds.orEmpty().size, if (valid) versionSources.staleThresholdKeys(manifest,rules)
                else rules.map { it.scopeKey }.toSet(),
            profile.status == "INVALID" && profile.runId != null && manifest?.tracksThresholdCases == true && manifest.ordinaryCaseHashes == null,
            details,input?.counts,joined?.let { linkedMapOf(it.pictures to "图文 · ${it.pictureText}",it.video to "视频综合 · ${it.videoText}") }.orEmpty())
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
        val active = checkNotNull(dao.profile(version)?.takeIf { it.status == "ACTIVE" }) {
            "启用版本已变更，请打开当前启用版本复制"
        }
        // 手工复制的草稿单独审核，不作为原批次的第二份来源或再次联动启用。
        val original = manifest(active.manifestJson)
        val unit = original?.unit
        val snapshot = if (unit?.updateKey == null) active.manifestJson
            else PreferenceJson.encode(original.copy(unit=unit.copy(updateKey=null)))
        dao.saveProfile(active.copy(
            manifestJson = snapshot,
            version = 0,
            status = "DRAFT",
            createdAtMillis = System.currentTimeMillis(),
            activatedAtMillis = null,
        ))
    }

    suspend fun deleteArchived(version: Long): Boolean = db.withTransaction {
        val fusion = ThresholdFusion(this@AiPreferenceRepository)
        check(dao.usableProfiles().none { row ->
            val unit = manifest(row.manifestJson)?.unit
            unit?.pictureSource == version || (unit?.kind == StudyKind.FUSION &&
                fusion.load(row.runId)?.let { it.pictures == version || it.video == version } == true)
        }) { "该版本是其他规则的学习依据，已保留" }
        dao.deleteArchived(version) == 1
    }

    suspend fun withdrawFusion(version: Long) = db.withTransaction {
        val profile = checkNotNull(dao.profile(version))
        check(profile.status == "ACTIVE" && manifest(profile.manifestJson)?.unit?.kind == StudyKind.FUSION)
        dao.saveProfile(profile.copy(status="ARCHIVED"))
    }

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

    suspend fun restoreIndividual(version: Long) = db.withTransaction {
        val profile = checkNotNull(dao.profile(version))
        check(profile.status == "ACTIVE" && manifest(profile.manifestJson)?.unit?.synthesis == true)
        dao.saveProfile(profile.copy(status="ARCHIVED"))
    }

    private class UpdateChanged : Exception()

    suspend fun activate(version: Long): Boolean = withContext(Dispatchers.IO) {
        val profile = dao.profile(version) ?: return@withContext false
        val unit = manifest(profile.manifestJson)?.unit
        if (unit?.kind != StudyKind.FUSION || unit.updateKey == null || profile.status != "DRAFT")
            return@withContext activateOne(version)
        val rule = rules(profile).singleOrNull() ?: return@withContext false
        if (overrides(profile)[rule.scopeKey]?.enabled == false) return@withContext false
        val input = ThresholdFusion(this@AiPreferenceRepository).load(profile.runId) ?: return@withContext false
        if (RuleUpdates(this@AiPreferenceRepository).sources(unit) != input) return@withContext false
        // 在写事务外验证实际图片，事务内重新核对版本与引用。任何一层失败都会整体回滚。
        val pictures = dao.profile(input.pictures) ?: return@withContext false
        val pictureUnit = manifest(pictures.manifestJson)?.unit ?: return@withContext false
        val current = try { StudyPlanner(this@AiPreferenceRepository).pictureStudy(input.tag) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { return@withContext false }
        if (current.option.hash != pictureUnit.pictureHash) return@withContext false
        try {
            db.withTransaction {
                if (dao.profile(version) != profile || dao.profile(input.pictures) != pictures ||
                    RuleUpdates(this@AiPreferenceRepository).sources(unit) != input) throw UpdateChanged()
                for (v in listOf(input.pictures,input.video,version)) {
                    if (dao.profile(v)?.status != "ACTIVE" && !activateOne(v,true)) throw UpdateChanged()
                }
                true
            }
        } catch (_: UpdateChanged) { false }
    }

    private suspend fun activateOne(version: Long, checkedPictures: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        // 解码可能耗时，在写事务外核对原图，入库前仍需重新校验版本与来源。
        val original = dao.profile(version) ?: return@withContext false
        val picture = manifest(original.manifestJson)?.unit?.takeIf { it.kind == StudyKind.PICTURES }
        if (picture != null && !checkedPictures) {
            val current = try { StudyPlanner(this@AiPreferenceRepository).pictureStudy(checkNotNull(picture.tag)) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { return@withContext false }
            if (current.option.hash != picture.pictureHash) {
                // 旧版关闭多帧时最多使用四条附加图。只允许原引用和单批指纹均完全匹配的旧版本。
                val tag = picture.tag ?: return@withContext false
                val refs = db.tagThresholdDao().references(tag)
                if (refs.size !in 5..6 || current.batches.size < 2) return@withContext false
                val legacy = StudyPlanner(this@AiPreferenceRepository).lesson(tag,refs.map { it.videoId }.toSet())
                if (legacy.option.hash != picture.pictureHash) return@withContext false
            }
        }
        db.withTransaction {
            val profile = dao.profile(version)?.takeIf { it == original } ?: return@withTransaction false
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
            val disabledByUser = compatible.unit != null && rules.isNotEmpty() && rules.all { overrides[it.scopeKey]?.enabled == false }
            if ((enabled.isEmpty() && !disabledByUser) || enabled.any { it.insufficientEvidence && overrides[it.scopeKey]?.reviewed != true }) return@withTransaction false
            if (videos.learned(profile.runId).keys.any { plan ->
                    enabled.any { it.scopeKey == plan.pair.key } && overrides[plan.pair.key]?.body == null && !videos.matches(plan,true)
                }) return@withTransaction false
            val unit = compatible.unit
            // 旧版合并草稿作为尚未更新范围的来源，不能覆盖新建的独立版本。
            val active = dao.activeProfiles()
            if (unit?.kind == StudyKind.FUSION) {
                val fusion = ThresholdFusion(this@AiPreferenceRepository)
                val input = fusion.load(profile.runId) ?: return@withTransaction false
                val rule = rules.singleOrNull() ?: return@withTransaction false
                if (unit.tag != input.tag || rule.tagIds != input.scope || rule.sourceNodeIds != input.sources ||
                    !fusion.valid(input)) return@withTransaction false
            } else if (unit?.synthesis == true) {
                val synthesis = VideoSynthesis(this@AiPreferenceRepository)
                val input = synthesis.load(profile.runId) ?: return@withTransaction false
                if (!synthesis.valid(input,unit.tag,true) || synthesis.results(input) == null ||
                    rules.singleOrNull()?.sourceNodeIds != input.sources.map { it.node }) return@withTransaction false
            } else if (unit?.kind == StudyKind.VIDEO && active.any {
                    manifest(it.manifestJson)?.unit?.let { other -> other.synthesis && other.tag == unit.tag } == true
                }) return@withTransaction false
            val occupied = mutableSetOf<String>()
            for (previous in active) {
                val before = manifest(previous.manifestJson) ?: continue
                before.unit?.let { occupied += it.slot }
                if (before.unit?.slot == unit?.slot) dao.saveProfile(previous.copy(status = "ARCHIVED"))
                else if (before.unit == null && unit != null) {
                    dao.saveProfile(previous.copy(manifestJson = PreferenceJson.encode(
                        before.copy(replacedSlots = before.replacedSlots.orEmpty() + unit.slot))))
                }
            }
            val updated = if (unit == null && occupied.isNotEmpty())
                compatible.copy(replacedSlots = compatible.replacedSlots.orEmpty() + occupied) else compatible
            dao.saveProfile(profile.copy(status = "ACTIVE", activatedAtMillis = System.currentTimeMillis(),
                manifestJson = PreferenceJson.encode(updated)))
            true
        }
    }

    internal suspend fun compatibleProfiles(tags: List<TagEntity>) = db.withTransaction {
        dao.activeProfiles().mapNotNull { profile ->
            val saved = manifest(profile.manifestJson)
            val checked = saved?.let { versionSources.check(profile.runId, it, tags) }
            if (checked == null) {
                dao.saveProfile(profile.copy(status = "INVALID"))
                null
            } else {
                if (saved != checked.manifest) dao.saveProfile(profile.copy(manifestJson = PreferenceJson.encode(checked.manifest)))
                profile to checked.manifest
            }
        }
    }

    internal suspend fun context(currentId: String, tags: List<TagEntity>, existing: Set<String>,
        frequent: Set<String>, selecting: () -> Unit = {}): PreferenceContext? = withContext(Dispatchers.IO) {
        val active = compatibleProfiles(db.tagDao().getAllEntities())
        val version = active.firstOrNull()?.first?.version ?: return@withContext null
        val candidates = tags.filter { it.enableAi && it.id > 0 }.associateBy { it.id }
        val preferred = tags.filter { it.tagName in existing }.flatMap { listOf(it.tagName, it.parentTagName) }.toSet()
        val author = tags.filter { it.tagName in frequent }.flatMap { listOf(it.tagName, it.parentTagName) }.toSet()
        val pictures = mutableMapOf<List<Long>,String>()
        val hashes = mutableMapOf<Long,String>()
        val supplements = mutableMapOf<List<Long>,MutableList<String>>()
        val pictureVersions = mutableMapOf<List<Long>,Long>()
        val videoVersions = mutableMapOf<List<Long>,Long>()
        val fused = mutableMapOf<List<Long>,String>()
        val compositeVersions = mutableMapOf<Long,MutableSet<Long>>()
        fun track(tag:Long,version:Long,fused:Boolean=false) {
            if (!CompositeScope.isGroup(tag)) return
            val used=compositeVersions.getOrPut(tag) { linkedSetOf() }
            if(fused) used.clear()
            used.add(version)
        }
        // 按标签覆盖旧视频补充。即使综合版暂时停用或失效，也不能静默恢复旧判断。
        val combinedTags = active.mapNotNull { it.second.unit?.takeIf { unit -> unit.synthesis }?.tag }.toSet()
        val synthesis = VideoSynthesis(this@AiPreferenceRepository)
        var ordinary = PreferenceContext(version,"",emptyList(),emptyList(),emptyList())
        selecting()
        for ((profile, source) in active) {
            val edits = overrides(profile)
            val rules = rules(profile)
            if (source.owns("history")) {
                val coverage = PreferenceJson.decode<Map<String, PreferenceRuleCoverage>>(profile.coverageJson).orEmpty()
                ordinary = PreferenceContextSelector.select(version,currentId,rules.filter { it.scope != "threshold" },
                    edits,coverage,candidates,preferred,author) { cases.get(it,tags)?.inLearningScope(source.excludedTagIds.orEmpty()) }
            }
            if (source.unit == null || source.unit.kind == StudyKind.PICTURES) {
                for ((scope,body) in thresholdRules(rules,edits,source)) {
                    val tag = scope.firstOrNull { candidates[it]?.tagName != ThresholdComparison.MODIFIER } ?: continue
                    if (!source.owns("pictures:$tag")) continue
                    val included = if (currentId.isEmpty()) false else
                        PreferenceJson.decode<Map<String,PreferenceRuleCoverage>>(profile.coverageJson)
                            ?.get("threshold:${scope.joinToString(",")}")?.caseIds?.contains(currentId) == true
                    if (CompositeScope.isGroup(tag) && included) continue
                    pictures[scope] = body
                    track(tag,profile.version)
                    if (!included) pictureVersions[scope] = profile.version
                    source.thresholdReferenceHashes?.get(tag)?.let { hashes[tag] = it }
                }
            }
            if (source.unit?.synthesis == true) {
                val rule = rules.singleOrNull() ?: continue
                val edit = edits[rule.scopeKey]
                if (edit?.enabled == false || rule.tagIds.any { !CompositeScope.isGroup(it) && it !in candidates }) continue
                val input = synthesis.load(profile.runId) ?: continue
                if (synthesis.valid(input,source.unit.tag,false,currentId)) {
                    supplements[rule.tagIds] = mutableListOf(edit?.body ?: rule.body)
                    videoVersions[rule.tagIds] = profile.version
                    rule.tagIds.forEach { track(it,profile.version) }
                }
            } else if (source.unit == null || source.unit.kind == StudyKind.VIDEO) {
                if (source.unit?.tag in combinedTags) continue
                for ((plan,result) in videos.learned(profile.runId)) {
                    if (plan.pair.tag in combinedTags) continue
                    val edit = edits[plan.pair.key]
                    if (!source.owns(plan.slot()) || edit?.enabled == false ||
                        plan.clips.values.any { it.id == currentId } || !videos.matches(plan)) continue
                    if (source.unit == null && edit?.body != null) continue
                    track(plan.pair.tag,profile.version)
                    val body = edit?.body ?: result.rule
                    supplements.getOrPut(plan.pair.scope) { mutableListOf() }
                        .add(plan.single?.let { "${it.title}：$body" } ?: body)
                }
            }
        }
        // 保留图文通道供其他供应商复用，仅在 OpenAI 渲染时选用同一份融合文字。
        val fusion = ThresholdFusion(this@AiPreferenceRepository)
        for ((profile,source) in active) {
            if (source.unit?.kind != StudyKind.FUSION) continue
            val rule = rules(profile).singleOrNull() ?: continue
            val edit = overrides(profile)[rule.scopeKey]
            if (edit?.enabled == false) continue
            val input = fusion.load(profile.runId) ?: continue
            val scope = rule.tagIds
            if (scope == input.scope && input.matches(pictureVersions[scope],videoVersions[scope],pictures[scope],
                    supplements[scope]?.singleOrNull(),synthesis.common())) {
                fused[scope] = edit?.body ?: rule.body
                scope.forEach { track(it,profile.version,true) }
            }
        }
        ordinary.copy(fusedRules=fused,videoRules = supplements.mapValues { it.value.joinToString("\n") },
            thresholdRules = pictures, thresholdReferenceHashes = hashes, compositeVersions=compositeVersions.mapValues { it.value.sorted() })
    }

    internal suspend fun thresholdRule(ordinaryTagId: Long, modifierTagId: Long): String? = withContext(Dispatchers.IO) {
        val source = compatibleProfiles(db.tagDao().getAllEntities()).firstOrNull {
            it.second.owns("pictures:$ordinaryTagId")
        } ?: return@withContext null
        thresholdRules(rules(source.first), overrides(source.first), source.second)[listOf(ordinaryTagId, modifierTagId).sorted()]
    }

    internal suspend fun thresholdRules(rules: List<PreferenceRule>, overrides: Map<String, PreferenceRuleOverride>,
        manifest: PreferenceManifest): Map<List<Long>, String> {
        val stale = versionSources.staleThresholdKeys(manifest, rules)
        return rules.filter { it.scope == "threshold" && it.scopeKey !in stale && overrides[it.scopeKey]?.enabled != false }
            .associate { it.tagIds to (overrides[it.scopeKey]?.body ?: it.body) }
    }

    private suspend fun checkProfile(profile: AiPreferenceRuleProfileEntity, tags: List<TagEntity>): PreferenceManifest? =
        manifest(profile.manifestJson)?.let { versionSources.check(profile.runId, it, tags)?.manifest }

    internal fun manifest(text: String): PreferenceManifest? = PreferenceJson.decode<PreferenceManifest>(text)?.let {
        runCatching { it.takeIf { value -> value.strategyVersion == PreferenceLearningPolicy.VERSION &&
            (value.cases.isNotEmpty() || value.videoOnly == true || value.unit?.kind in setOf(StudyKind.PICTURES,StudyKind.FUSION)) && value.tags.isNotEmpty() } }.getOrNull()
    }

    internal fun rules(profile: AiPreferenceRuleProfileEntity): List<PreferenceRule> =
        PreferenceJson.decode<List<PreferenceRule>>(profile.rulesJson).orEmpty()

    internal fun overrides(profile: AiPreferenceRuleProfileEntity): Map<String, PreferenceRuleOverride> =
        PreferenceJson.decode<Map<String, PreferenceRuleOverride>>(profile.overridesJson).orEmpty()
}
