package com.blitz.downloader.data

import android.util.Log
import androidx.room.withTransaction
import com.blitz.downloader.data.db.AiPreferenceNodeEntity
import com.blitz.downloader.data.db.AiPreferenceRuleProfileEntity
import com.blitz.downloader.llm.AiAnalysisLogEntry
import com.blitz.downloader.llm.AiAnalysisLogStatus
import com.blitz.downloader.llm.AiAnalysisLogStore
import com.blitz.downloader.llm.OpenAiUsage
import com.blitz.downloader.llm.LlmProvider
import com.blitz.downloader.llm.LlmResponseException
import com.blitz.downloader.llm.PreferenceLearningRequest
import com.blitz.downloader.model.*
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class PreferenceLearningRunner(
    private val repository: AiPreferenceRepository,
    private val requestTimeoutMillis: Long = PreferenceLearningPolicy.TIMEOUT_MILLIS,
    private val videoReader: (suspend (VideoPlan) -> com.blitz.downloader.llm.providers.VideoFinding)? = null,
    private val providerResolver: () -> List<LlmProvider> = repository::providers,
) {
    private val dao = repository.dao
    private val db = repository.db

    private data class Derived(val rule: PreferenceRule, val caseIds: List<String>, val evidenceIds: List<String>)
    private data class Checkpoint(val cases: List<String>, val derived: List<Derived>)
    private class Stale : Exception("学习资料或模型已变化，请重新生成计划")
    private class Uncertain : Exception("请求可能已计费。继续前请确认重试")
    private class RequestTimedOut : Exception("等待 AI 响应超时。请求可能已计费，继续前请确认重试。")
    private class Failed(val messageForUser: String) : Exception(messageForUser)

    suspend fun run(id: String, retryUncertain: Boolean, cancelledByUser: () -> Boolean, progress: (Int, Int, Int) -> Unit) {
        val saved = db.withTransaction {
            val candidate = dao.run(id) ?: return@withTransaction null
            if (!retryUncertain && dao.hasUncertainNode(id)) return@withTransaction null
            val started = dao.beginRun(id, System.currentTimeMillis())
            candidate.takeIf { started > 0 }
        } ?: return
        val sources = repository.manifest(saved.manifestJson)
        val plan = PreferenceJson.decode<List<PreferenceProvider>>(saved.providerPlanJson)
        val providers by lazy(providerResolver)
        var current: AiPreferenceNodeEntity? = null
        val processed = mutableSetOf<String>()
        val successes = mutableSetOf<String>()

        suspend fun status(status: String, error: String? = null) {
            val latest = dao.run(id) ?: return
            if (latest.status == "STALE" && status != "STALE") return
            val total = dao.nodeCount(id)
            val completed = maxOf(latest.completedNodeCount, successes.size)
            val covered = maxOf(latest.processedCaseCount, processed.size)
            dao.saveRun(latest.copy(status = status, completedNodeCount = completed,
                plannedNodeCount = total, processedCaseCount = covered, lastError = error,
                updatedAtMillis = System.currentTimeMillis()))
            progress(completed, total, covered)
        }

        suspend fun validate(): PreferenceManifest {
            if (dao.runStatus(id) == "STALE" || sources == null || plan.isNullOrEmpty() ||
                saved.strategyVersion != PreferenceLearningPolicy.VERSION ||
                !repository.cases.compatible(sources, db.tagDao().getAllEntities())) throw Stale()
            if (sources.unit?.synthesis == true || sources.unit?.kind == StudyKind.FUSION) {
                if (plan.singleOrNull()?.providerId != "openai" ||
                    sources.unit.owner != VideoSettings.permission(repository.appContext)) throw Stale()
            } else if (sources.unit?.kind == StudyKind.VIDEO) return sources
            if (sources.unit?.kind == StudyKind.PICTURES && sources.unit.owner != VideoSettings.permission(repository.appContext)) throw Stale()
            if (sources.unit?.kind == StudyKind.PICTURES) {
                val tag = sources.unit.tag ?: throw Stale()
                val dao = db.tagThresholdDao()
                if (db.referenceHash(dao.examples(tag),dao.references(tag)) != sources.thresholdReferenceHashes?.get(tag))
                    throw Stale()
            }
            val configured = providerResolver()
            if (configured.isEmpty() || plan.any { target -> configured.none { it.providerId == target.providerId && it.modelId == target.modelId } }) {
                throw Stale()
            }
            return sources
        }

        suspend fun checkpoint(
            node: AiPreferenceNodeEntity,
            stage: String,
            request: suspend () -> PreferenceLearningRequest,
            derive: (List<PreferenceRule>) -> Checkpoint,
        ): Checkpoint {
            currentCoroutineContext().ensureActive()
            if (node.status == "SUCCEEDED") {
                val loaded = checkNotNull(PreferenceJson.decode<Checkpoint>(node.outputJson.orEmpty()))
                successes += node.nodeId
                processed += loaded.cases
                return loaded
            }
            if (node.status == "UNCERTAIN" && !retryUncertain) throw Uncertain()
            if (dao.runStatus(id) == "STALE") throw Stale()
            val input = request()
            val active = node.copy(status = "RUNNING")
            val attempts = PreferenceJson.decode<List<Map<String,Any?>>>(node.diagnosticsJson ?: "[]")
                .orEmpty().takeLast(15).toMutableList()
            val phase = when {
                input.thresholdFusion -> "门槛融合"
                stage == "MERGING" -> "合并"
                else -> "提炼"
            }
            var remainingMillis = requestTimeoutMillis
            var result: Checkpoint? = null
            var lastFailure: String? = null
            for (target in plan.orEmpty()) {
                currentCoroutineContext().ensureActive()
                if (remainingMillis <= 0) throw Failed("AI 请求耗时达到上限，可重试")
                // 每次发送前核对完整清单。资料校验和落库不占用 AI 请求的时间预算。
                val validationStarted = System.nanoTime()
                validate()
                val validationMillis = (System.nanoTime() - validationStarted) / 1_000_000
                val provider = providers.first { it.providerId == target.providerId && it.modelId == target.modelId }
                if (current == null) {
                    db.withTransaction {
                        if (dao.runStatus(id) == "STALE") throw Stale()
                        dao.saveNode(active)
                        status(stage)
                    }
                    current = active
                }
                Log.i(LOG_TAG, "发送请求 run=$id stage=$stage provider=${target.providerId} validationMs=$validationMillis budgetMs=$remainingMillis")
                val started = System.nanoTime()
                val response = withTimeoutOrNull(remainingMillis) { provider.learnPreference(input) }
                val elapsedMillis = (System.nanoTime() - started) / 1_000_000
                remainingMillis -= elapsedMillis
                val error = if (response == null) RequestTimedOut() else response.exceptionOrNull()
                if (error is CancellationException) throw error
                val errorType = error?.javaClass?.simpleName
                val providerError = error as? LlmResponseException
                val failureDetail = providerError?.failureDetail?.let {
                    com.blitz.downloader.llm.AiAnalysisLogFormatter.redactSecrets(it).take(280)
                } ?: when (error) {
                    is RequestTimedOut -> "等待 AI 响应超时"
                    is IOException -> "网络连接失败或中断"
                    else -> null
                }
                Log.i(LOG_TAG, "请求结束 run=$id stage=$stage provider=${target.providerId} networkMs=$elapsedMillis result=${errorType ?: "OK"}")
                attempts += mapOf("provider" to target.providerId, "model" to target.modelId,
                    "phase" to phase, "node" to node.nodeId.removePrefix("$id-").take(20),
                    "elapsedMs" to elapsedMillis,
                    "usage" to (response?.getOrNull()?.diagnostics ?: providerError?.diagnostics)?.tokenUsage,
                    "errorType" to errorType, "failureDetail" to failureDetail)
                if (error == null && response != null) {
                    try {
                        result = derive(response.getOrThrow().rules)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        val reason = (e as? Failed)?.messageForUser ?: "本地校验异常（${e.javaClass.simpleName}）"
                        attempts[attempts.lastIndex] = attempts.last() + mapOf(
                            "errorType" to "Validation", "failureDetail" to reason)
                        dao.saveNode(active.copy(status = if (sources?.unit != null) "UNCERTAIN" else "FAILED",
                            diagnosticsJson = PreferenceJson.encode(attempts)))
                        throw if (sources?.unit == null && e is Failed) e
                            else Failed("$phase · ${target.modelId} · $reason")
                    }
                    break
                }
                dao.saveNode(active.copy(diagnosticsJson = PreferenceJson.encode(attempts)))
                if (error is RequestTimedOut) throw error
                if (sources?.unit != null && ((error is IOException && target == plan?.lastOrNull()) || providerError?.diagnostics?.tokenUsage != null)) {
                    dao.saveNode(active.copy(status="UNCERTAIN",diagnosticsJson=PreferenceJson.encode(attempts)))
                    throw Failed("$phase · ${target.modelId} · ${failureDetail ?: "请求结果未确认"}。可能已计费，请核对后重试。")
                }
                lastFailure = failureDetail?.let { "${phase}规则失败（${target.modelId}）。$it" }
                if (error !is IOException && providerError?.retryable != true) {
                    throw Failed(lastFailure ?: "${phase}规则失败（${target.modelId}）。服务拒绝请求、配置无效或响应格式无效")
                }
            }
            val completed = result ?: throw Failed(lastFailure ?: "学习服务网络请求失败或已限流，可重试")
            db.withTransaction {
                dao.saveNode(active.copy(status = "SUCCEEDED", outputJson = PreferenceJson.encode(completed),
                    diagnosticsJson = PreferenceJson.encode(attempts)))
                successes += node.nodeId
                processed += completed.cases
                status(stage)
            }
            current = null
            return completed
        }

        // 任务根节点仍保存完整快照。每批有独立检查点，重试时跳过已付费成功的部分。
        suspend fun child(suffix: String, hash: String): AiPreferenceNodeEntity {
            val key = "$id-$suffix"
            return dao.node(key)?.also { if (it.inputJson != hash) throw Stale() }
                ?: AiPreferenceNodeEntity(key,id,"THRESHOLD_BATCH",PreferenceJson.hash(hash),hash,"[]","PENDING",null,null)
        }

        suspend fun PreferenceLearningRequest.enhance(input: SynthesisPlan?): PreferenceLearningRequest {
            val preview = input?.visual ?: return this
            val tag = input.sources.first().plan.pair.tag
            if (!VideoSynthesis(repository).valid(input,tag,true)) throw Stale()
            val (actual,images) = try { StudyPlanner(repository).visualLesson(tag,input) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { throw Failed("增强门槛图不可用，请检查选图后重新预览或改用文字提炼") }
            if (actual != preview) throw Stale()
            return copy(images=if (!thresholdRollup) images else images.map { (caption,image) ->
                val batch = sampleKeys?.entries?.firstOrNull { image.source in it.value }?.key ?: throw Stale()
                "$batch · $caption" to image
            })
        }

        suspend fun combine(root: AiPreferenceNodeEntity, leaves: List<Derived>, common: String,
                            synthesis: SynthesisPlan? = null, anchors: Map<String,Map<String,String>> = emptyMap()): Derived {
            var level = leaves
            var depth = 0
            while (level.size > 1) {
                val groups = level.chunked(PreferenceLearningPolicy.MAX_CHILDREN)
                level = groups.mapIndexed { index, rows ->
                    if (rows.size == 1) return@mapIndexed rows.single()
                    val scope = rows.first().rule.tagIds
                    val summaries = rows.mapIndexed { i,d ->
                        "S${i+1}" to (d.rule.analysis?.let { mapOf("rule" to d.rule.body,"analysis" to it) } ?: d.rule.body)
                    }.toMap()
                    val text = PreferenceJson.encode(mapOf("tagIds" to scope, "commonRules" to common,
                        "type" to if (root.stage == "PICTURES") "图文" else "视频动态", "sources" to summaries,
                        "definition" to synthesis?.sources?.first()?.plan?.pair?.definition,
                        "主样例原始观察（已计入各批，不重复计票）" to anchors.takeIf { groups.size == 1 && it.isNotEmpty() }))
                    val target = if (groups.size == 1) root else child("aggregate-$depth-$index",PreferenceJson.hash(text))
                    checkpoint(target,"MERGING",{ PreferenceLearningRequest(text,merging=true,thresholdRollup=true,
                        partialVideo=groups.size > 1 && root.stage == "VIDEO_SYNTHESIS",
                        commonRules=common, evidenceLabels=summaries.keys.associateWith { "批次 $it" },
                        explicitSources=rows.mapIndexedNotNull { i,d ->
                            if (d.rule.analysis?.inferences?.any { it.level == "explicit" } == true) "S${i+1}" else null
                        }.toSet(),
                        sampleKeys=rows.mapIndexed { i,d -> "S${i+1}" to d.caseIds.toSet() }.toMap())
                            .enhance(synthesis.takeIf { groups.size == 1 }) }) { rules ->
                        val rule = rules.singleOrNull()
                        if (rule == null || rule.scope != "threshold" || rule.tagIds != scope ||
                            rule.sourceNodeIds.toSet() != summaries.keys || rule.representativeCaseIds.isNotEmpty())
                            throw Failed("汇总规则必须对应当前标签并引用本轮全部批次")
                        val ids = rows.flatMap { it.caseIds }.distinct()
                        val result = rule.copy(sourceNodeIds=rows.flatMap { it.rule.sourceNodeIds }.distinct(),
                            representativeCaseIds=rows.flatMap { it.rule.representativeCaseIds }.distinct().take(8),
                            insufficientEvidence=rule.insufficientEvidence || rows.any { it.rule.insufficientEvidence })
                        Checkpoint(ids,listOf(Derived(result,ids,ids)))
                    }.derived.single()
                }
                depth++
            }
            return level.single()
        }

        try {
            val manifest = validate()
            val unit = manifest.unit
            if (unit?.kind == StudyKind.FUSION) {
                val fusion = ThresholdFusion(repository)
                val updates = RuleUpdates(repository)
                val pending = dao.node("$id-fusion") ?: throw Stale()
                if (unit.updateKey != null && pending.stage == "WAIT_FOR_SOURCES") {
                    val next = updates.sources(unit) ?: throw Failed(
                        "本批图文或视频依据未就绪。请先查看同次任务，重试失败项，或核实证据不足的草稿，再仅重试融合。")
                    dao.saveNode(pending.copy(stage="THRESHOLD_FUSION",inputHash=next.hash,inputJson=PreferenceJson.encode(next)))
                }
                val input = fusion.load(id) ?: throw Stale()
                val node = dao.node("$id-fusion") ?: throw Stale()
                suspend fun matching() = if (unit.updateKey == null) fusion.valid(input) else updates.sources(unit) == input
                if (unit.tag != input.tag || !matching()) throw Stale()
                val reports = mapOf("P" to input.pictures,"V" to input.video).mapNotNull { (key,version) ->
                    val profile = dao.profile(version) ?: throw Stale()
                    val original = repository.rules(profile).singleOrNull { it.scope == "threshold" && it.tagIds == input.scope }
                    original?.analysis?.takeIf { repository.overrides(profile)[original.scopeKey]?.body == null }?.let { key to it }
                }.toMap()
                val result = checkpoint(node,"MERGING",{ input.request(reports) }) { rules ->
                    val rule = input.checked(rules) ?: throw Failed("融合规则必须对应当前组合并引用图文和视频两项来源")
                    Checkpoint(emptyList(),listOf(Derived(rule,emptyList(),emptyList())))
                }
                db.withTransaction {
                    validate()
                    if (!matching()) throw Stale()
                    dao.saveProfile(AiPreferenceRuleProfileEntity(runId=id,status="DRAFT",
                        rulesJson=PreferenceJson.encode(listOf(result.derived.single().rule)),manifestJson=PreferenceJson.encode(manifest),
                        overridesJson="{}",coverageJson="{}",createdAtMillis=System.currentTimeMillis(),activatedAtMillis=null))
                    status("READY_FOR_REVIEW")
                }
                return
            }
            if (unit?.synthesis == true) {
                val synthesis = VideoSynthesis(repository)
                val input = synthesis.load(id) ?: throw Stale()
                val node = dao.node("$id-synthesis") ?: throw Stale()
                if (!synthesis.valid(input,unit.tag,true)) throw Stale()
                val findings = synthesis.results(input)
                    ?: throw Failed("本组有视频依据尚未完成。请先重试失败的视频，再仅重试综合提炼。也可以另选已有结果综合。")
                val parts = input.sources.indices.chunked(VIDEO_BATCH)
                val partial = parts.size > 1
                val leaves = parts.mapIndexed { i, indices ->
                    val part = input.copy(sources=indices.map(input.sources::get))
                    val target = if (partial) child("video-text-$i",PreferenceJson.hash(PreferenceJson.encode(part))) else node
                    val request = part.request(indices.map(findings::get)).copy(partialVideo=partial)
                    checkpoint(target,"MERGING",{ if (partial) request else request.enhance(input) }) { rules ->
                        val result = part.checked(rules,partial) ?: throw Failed("需要一条本标签的综合规则，并完整引用本组来源编号")
                        Checkpoint(part.ids,listOf(Derived(result,part.ids,part.ids)))
                    }.derived.single()
                }
                val merged = combine(node,leaves,input.common,input,input.anchors(findings)).rule
                val rule = merged.copy(representativeCaseIds=input.ids,
                    insufficientEvidence=merged.insufficientEvidence || !input.roles.containsAll(listOf("upper","lower")))
                if (!synthesis.valid(input,unit.tag,true)) throw Stale()
                db.withTransaction {
                    validate()
                    dao.saveProfile(AiPreferenceRuleProfileEntity(runId=id,status="DRAFT",
                        rulesJson=PreferenceJson.encode(listOf(rule)),manifestJson=PreferenceJson.encode(manifest),
                        overridesJson="{}",coverageJson="{}",createdAtMillis=System.currentTimeMillis(),activatedAtMillis=null))
                    status("READY_FOR_REVIEW")
                }
                return
            }
            if (unit?.kind == StudyKind.PICTURES) {
                val node = dao.node("$id-pictures") ?: throw Stale()
                val planner = StudyPlanner(repository)
                val tag = unit.tag ?: throw Stale()
                val study = try { planner.pictureStudy(tag) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { throw Failed("门槛图无法读取，请检查两侧原片和选图") }
                if (study.option.hash != unit.pictureHash || node.inputJson != unit.pictureHash) throw Stale()
                val scope = listOf(tag,study.option.modifier).sorted()
                val previous = unit.pictureSource?.let { version ->
                    val source = dao.profile(version) ?: throw Stale()
                    val original = repository.manifest(source.manifestJson)?.unit ?: throw Stale()
                    if (original.kind != StudyKind.PICTURES || original.pictureSource != null ||
                        original.tag != tag || original.visualHash != study.option.visualHash ||
                        original.owner != unit.owner) throw Stale()
                    source.runId ?: throw Stale()
                }
                val leaves = study.batches.mapIndexed { index, batch ->
                    val lesson = study.single ?: planner.lesson(tag,batch.ids)
                    if (lesson.option.hash != batch.hash) throw Stale()
                    val target = if (study.batches.size == 1) node else child("picture-part-$index",batch.hash)
                    val ids = lesson.reasons.keys.toList()
                    val prior = previous?.let {
                        val suffix = if (study.batches.size == 1) "pictures" else "picture-part-$index"
                        val old = dao.node("$it-$suffix")?.takeIf { row -> row.status == "SUCCEEDED" } ?: throw Stale()
                        val stored = PreferenceJson.decode<Checkpoint>(old.outputJson.orEmpty()) ?: throw Stale()
                        val priorRule = stored.derived.singleOrNull()?.rule ?: throw Stale()
                        if (stored.cases != ids || priorRule.tagIds != scope) throw Stale()
                        priorRule.analysis?.let { PreferenceJson.encode(mapOf("body" to priorRule.body,"analysis" to it)) }
                            ?: priorRule.body
                    }
                    val feedback=unit.corrections.orEmpty()
                    if(feedback.isNotEmpty() && index==0) {
                        val current=db.corrections(manifest.excludedTagIds.orEmpty(),checkNotNull(unit.tag))
                        if(feedback.any { current[it.key]!=it.value }) throw Stale()
                    }
                    checkpoint(target,"RUNNING",{
                        val request=lesson.request(target.nodeId,prior)
                        if(feedback.isEmpty() || index!=0) request else {
                            request.copy(input=request.input+"\n人工综合纠偏（仅作为判断差异，主次调整不表示单项达标，不可推定未观察事实）\n"+
                                PreferenceJson.encode(feedback.values))
                        }
                    }) { rules ->
                        val rule = rules.singleOrNull()
                        if (rule == null || rule.scope != "threshold" || rule.tagIds != scope)
                            throw Failed("需要一条对应当前标签与夯的门槛规则")
                        if (rule.sourceNodeIds.any { it != target.nodeId } || rule.representativeCaseIds.any { it !in ids })
                            throw Failed("门槛图文规则引用了本组之外的来源")
                        Checkpoint(ids,listOf(Derived(rule.copy(sourceNodeIds=listOf(target.nodeId),
                            representativeCaseIds=rule.representativeCaseIds.ifEmpty { ids.take(8) }),ids,ids)))
                    }.derived.single()
                }
                val result = combine(node,leaves,VideoSynthesis(repository).common())
                val ids = result.caseIds
                val rule = result.rule
                val examples = db.tagThresholdDao().examples(tag) ?: throw Stale()
                val below = (listOf(examples.lowerVideoId) + db.tagThresholdDao().references(examples.tagId)
                    .filterNot { it.positive }.map { it.videoId }).intersect(ids.toSet()).toList()
                val coverage = PreferenceRuleCoverage(ids,ids - below.toSet(),below,emptyList(),ids)
                db.withTransaction {
                    validate()
                    dao.saveProfile(AiPreferenceRuleProfileEntity(runId=id,status="DRAFT",
                        rulesJson=PreferenceJson.encode(listOf(rule)),manifestJson=PreferenceJson.encode(manifest),
                        overridesJson=PreferenceJson.encode(manifest.overrides),
                        coverageJson=PreferenceJson.encode(mapOf(rule.scopeKey to coverage)),
                        createdAtMillis=System.currentTimeMillis(),activatedAtMillis=null))
                    status("READY_FOR_REVIEW")
                }
                return
            }
            val groups = mutableMapOf<String, MutableList<Pair<String, Derived>>>()
            // 只批量读取 ID，再逐条读取检查点，避免大任务把整批输入和输出塞进 CursorWindow。
            for (nodeId in dao.leafNodeIds(id)) {
                val node = checkNotNull(dao.node(nodeId))
                val leaf = checkNotNull(PreferenceJson.decode<LearningLeaf>(node.inputJson))
                var evidenceIds = leaf.photos.map { it.caseId }
                val result = checkpoint(node, "RUNNING", {
                    val images = leaf.photos.mapNotNull { photo ->
                        if (AiPreferenceCases.fileFingerprint(photo.path) != photo.fingerprint) throw Stale()
                        PreferenceLearningPlanner.loadPhoto(photo)?.let { photo.caseId to it }
                    }
                    evidenceIds = images.map { it.first }
                    val text = leaf.copy(photos = leaf.photos.filter { it.caseId in evidenceIds }).input(node.nodeId)
                    if (text.preferenceBytes() > PreferenceLearningPolicy.MAX_TEXT_BYTES) throw Failed("本批案例超过输入预算，请缩小学习范围")
                    PreferenceLearningRequest(text, images, historyOnly = unit?.kind == StudyKind.HISTORY)
                }) { rules ->
                    val tagIds = leaf.tags.map { it.id }.toSet()
                    val derived = rules.map { rule ->
                        if (unit?.kind == StudyKind.HISTORY && rule.scope == "threshold") throw Failed("普通偏好返回了门槛规则")
                        if (rule.tagIds.any { it !in tagIds }) throw Failed("模型引用了本批次以外的标签")
                        if (rule.sourceNodeIds.any { it != node.nodeId }) throw Failed("模型引用了错误的来源节点")
                        if (rule.representativeCaseIds.any { it !in leaf.caseIds }) throw Failed("模型引用了本批次以外的案例")
                        val related = leaf.parts.filter { part ->
                            if (rule.scope == "threshold") part.thresholdDecisions.orEmpty().any(rule::covers)
                            else part.decisions.isNotEmpty() && (rule.scope == "global" ||
                                part.caseId in rule.representativeCaseIds ||
                                part.decisions.any { it.tagId in rule.tagIds } || part.currentTagIds.any { it in rule.tagIds })
                        }.map { it.caseId }.distinct()
                        if (related.isEmpty()) throw Failed("模型返回的规则没有关联案例")
                        if (rule.scope == "threshold" && rule.representativeCaseIds.any { it !in related })
                            throw Failed("夯规则引用了其他属性的案例")
                        Derived(rule.copy(sourceNodeIds = listOf(node.nodeId)), related, evidenceIds.intersect(related.toSet()).sorted())
                    }
                    if (derived.isEmpty()) throw Failed("模型未返回任何规则")
                    Checkpoint(leaf.caseIds, derived)
                }
                result.derived.forEach { groups.getOrPut(it.rule.scopeKey, ::mutableListOf).add(node.nodeId to it) }
            }

            val tags = db.tagDao().getAllEntities()
            val excludedTagIds = manifest.excludedTagIds.orEmpty()
            val sourceCases = manifest.cases.associate {
                it.id to (repository.cases.get(it.id, tags) ?: throw Stale())
            }
            val allCases = sourceCases.mapValues { (_, case) ->
                val sample = if (unit?.kind == StudyKind.HISTORY) case.ordinary() else case
                sample?.inLearningScope(excludedTagIds) ?: throw Stale()
            }
            val tagsByName = tags.associateBy { it.tagName }
            val tagParents = tags.associate { it.id to tagsByName[it.parentTagName]?.id }
            fun matchesTag(rule: PreferenceRule, tagId: Long): Boolean =
                rule.scope == "global" || tagId in rule.tagIds ||
                    (rule.scope == "category" && tagParents[tagId] in rule.tagIds)
            fun hasHumanJudgment(rule: PreferenceRule, case: LearningCase, judgment: PreferenceJudgment): Boolean =
                if (rule.scope == "threshold") {
                    case.thresholdDecisions.orEmpty().any {
                        rule.covers(it) && it.positive == (judgment == PreferenceJudgment.POSITIVE)
                    }
                } else {
                    case.decisions.any { it.source.isHuman && it.judgment == judgment && matchesTag(rule, it.tagId) }
                }

            val finished = mutableListOf<Derived>()
            val overrides = manifest.overrides.mapValues { (_, edit) -> edit.copy(reviewed = edit.reviewed && edit.editedContent != null) }
            for ((scope, initial) in groups.toSortedMap()) {
                var level = initial.toList()
                while (level.size > 1) {
                    val next = mutableListOf<Pair<String, Derived>>()
                    var index = 0
                    while (index < level.size) {
                        var children = level.drop(index).take(PreferenceLearningPolicy.MAX_CHILDREN)
                        val manual = overrides[scope]?.body
                        fun input() = PreferenceLearningPlanner.mergeInput(scope, children.map { it.first to it.second.rule }, manual)
                        while (children.size > 1 && input().preferenceBytes() > PreferenceLearningPolicy.MAX_TEXT_BYTES - 1024) {
                            children = children.dropLast(1)
                        }
                        index += children.size
                        if (children.size == 1) {
                            next += children.single()
                            continue
                        }
                        val text = input()
                        val hash = PreferenceJson.hash(text)
                        val node = dao.mergeNode(id, hash) ?: AiPreferenceNodeEntity("$id-merge-$hash", id, "MERGE",
                            hash, text, PreferenceJson.encode(children.map { it.first }), "PENDING", null, null)
                        val childIds = children.map { it.first }
                        val relevant = children.flatMap { it.second.caseIds }.distinct().sorted()
                        val relevantIds = relevant.toSet()
                        val evidence = children.flatMap { it.second.evidenceIds }.distinct().sorted()
                        val shownCaseIds = children.flatMap { it.second.rule.representativeCaseIds }.toSet()
                        val result = checkpoint(node, "MERGING", { PreferenceLearningRequest(text, merging = true, historyOnly = unit?.kind == StudyKind.HISTORY) }) { rules ->
                            val rule = rules.singleOrNull()
                            if (rule?.scopeKey != scope || rule.sourceNodeIds.any { it !in childIds } ||
                                rule.representativeCaseIds.any { it !in shownCaseIds }) {
                                throw Failed("合并结果的来源或规则作用域无效")
                            }
                            val childNegative = children.flatMap { it.second.rule.negativeSignals }.distinct()
                            val merged = if (rule.negativeSignals.isEmpty() && childNegative.isNotEmpty()) {
                                val candidate = rule.copy(negativeSignals = childNegative.take(1))
                                if (candidate.body.codePointCount(0, candidate.body.length) <= PreferenceLearningPolicy.MAX_RULE_LENGTH) candidate else rule
                            } else rule
                            val candidates = (rule.representativeCaseIds + shownCaseIds).filter { it in relevantIds }
                            val positives = candidates.filter {
                                hasHumanJudgment(rule, allCases.getValue(it), PreferenceJudgment.POSITIVE)
                            }
                            val negatives = candidates.filter {
                                hasHumanJudgment(rule, allCases.getValue(it), PreferenceJudgment.NEGATIVE)
                            }
                            val bounded = merged.copy(
                                sourceNodeIds = childIds,
                                representativeCaseIds = selectRepresentatives(candidates, positives, negatives, evidence),
                            )
                            Checkpoint(emptyList(), listOf(Derived(bounded, relevant, evidence)))
                        }
                        next += node.nodeId to result.derived.single()
                    }
                    check(next.size < level.size) { "合并摘要超过预算" }
                    level = next
                }
                finished += level.single().second
            }

            check(processed == allCases.keys) { "案例覆盖未完成" }
            val videoNodes = db.thresholdVideoDao().nodes(id)
            check(finished.isNotEmpty() || (manifest.videoOnly == true && allCases.isEmpty() && videoNodes.isNotEmpty())) {
                "学习返回空规则，无法生成草稿"
            }
            val coverage = finished.associate { derived ->
                val relevant = derived.caseIds.mapNotNull(allCases::get)
                val rule = derived.rule
                fun ids(judgment: PreferenceJudgment) = relevant.filter { case ->
                    hasHumanJudgment(rule, case, judgment)
                }.map { it.id }
                rule.scopeKey to PreferenceRuleCoverage(derived.caseIds, ids(PreferenceJudgment.POSITIVE),
                    ids(PreferenceJudgment.NEGATIVE),
                    if (rule.scope == "threshold") emptyList() else
                        relevant.filter { case -> case.decisions.any { !it.source.isHuman && matchesTag(rule, it.tagId) } }.map { it.id },
                    derived.evidenceIds)
            }
            val generatedRules = finished.map { derived ->
                val rule = derived.rule
                val counts = coverage.getValue(rule.scopeKey)
                val manual = (counts.positiveIds + counts.negativeIds).distinct()
                rule.copy(insufficientEvidence = rule.insufficientEvidence || manual.size < 2 || counts.evidenceIds.isEmpty(),
                    representativeCaseIds = selectRepresentatives(
                        rule.representativeCaseIds + counts.unknownIds + counts.caseIds,
                        counts.positiveIds, counts.negativeIds, counts.evidenceIds,
                    ))
            }
            val generatedKeys = generatedRules.map { it.scopeKey }.toSet()
            val retained = overrides.filterKeys { it !in generatedKeys }.mapNotNull { (key, edit) ->
                val text = edit.body?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val scope = key.substringBefore(':')
                val ids = key.substringAfter(':').split(',').mapNotNull(String::toLongOrNull)
                if (scope !in setOf("global", "category", "tag", "threshold") || ids.any { it !in manifest.tags }) return@mapNotNull null
                PreferenceRule(scope, ids, text, emptyList(), emptyList(), emptyList(), emptyList(),
                    emptyList(), emptyList(), insufficientEvidence = false)
            }
            val rules = (generatedRules + retained).toMutableList()
            val videos = ThresholdVideos(repository.appContext,db)
            for (node in videoNodes) {
                val input = PreferenceJson.decode<VideoPlan>(node.inputJson) ?: throw Stale()
                if (node.inputHash != PreferenceJson.hash(node.inputJson) || !videos.valid(input)) throw Stale()
                val pair = input.pair
                if (node.status != "SUCCEEDED") {
                    if (node.status == "UNCERTAIN" && !retryUncertain) throw Uncertain()
                    dao.saveNode(node.copy(status = "RUNNING"))
                    var usage = ""
                    val uploads = mutableListOf<String>()
                    var tokens: OpenAiUsage? = null
                    var completed = false
                    val started = android.os.SystemClock.elapsedRealtime()
                    try {
                        val finding = videoReader?.invoke(input) ?: videos.request(input,null,"",{ tokens=it; usage = it.describe() },uploads::add) {
                            dao.runStatus(id) != "STALE" && !cancelledByUser()
                        }
                        val elapsed = android.os.SystemClock.elapsedRealtime() - started
                        if (usage.isBlank()) usage = finding.usage.describe()
                        val metrics = uploads.joinToString(" / ") + "\n视频学习 · $elapsed ms · $usage · 推荐 ${finding.frames.size} · 无效 ${finding.rejected}"
                        dao.saveNode(node.copy(status="SUCCEEDED",outputJson=PreferenceJson.encode(finding),diagnosticsJson=listOfNotNull(node.diagnosticsJson,metrics).joinToString("\n").takeLast(4000)))
                        completed = true
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        val elapsed = android.os.SystemClock.elapsedRealtime()-started
                        val reason = (e as? com.blitz.downloader.llm.providers.VideoFailure)?.detail ?: when (e) {
                            is java.io.InterruptedIOException -> "网络请求超时"
                            is IOException -> "网络连接失败"
                            else -> "返回或文件校验失败（${e.javaClass.simpleName}）"
                        }
                        val phase = if (uploads.size < input.clips.size) "文件准备" else "视频读取与校验"
                        val info = "$phase · ${com.blitz.downloader.llm.providers.ThresholdVideoProtocol.MODEL} · $elapsed ms · $reason · $usage"
                        dao.saveNode(node.copy(status="UNCERTAIN",diagnosticsJson=listOfNotNull(node.diagnosticsJson,info).joinToString("\n").takeLast(4000)))
                        throw Failed("${pair.name} 视频学习$reason。可能已计费，请核对后继续。")
                    } finally {
                        AiAnalysisLogStore.addEntry(AiAnalysisLogEntry(java.util.UUID.randomUUID().toString(),input.clips.values.first().id,
                            videoTitle="视频学习 · ${pair.name} × 夯 · ${input.label}",durationMs=android.os.SystemClock.elapsedRealtime()-started,
                            status=if (completed) AiAnalysisLogStatus.SUCCESS else AiAnalysisLogStatus.FAILED,
                            requestFramesSummary=uploads.joinToString(" / "),openAiUsage=listOfNotNull(tokens),
                            errorMessage=if (completed) null else "未确认完成，可能已计费"))
                    }
                }
                successes += node.nodeId
                processed += input.clips.values.map { it.id }
                if (unit?.evidenceOnly == true) {
                    validate()
                    status("EVIDENCE_READY")
                    return
                }
                status("MERGING")
                if (rules.none { it.scopeKey == pair.key }) {
                    val finding = dao.node(node.nodeId)?.outputJson?.let {
                        PreferenceJson.decode<com.blitz.downloader.llm.providers.VideoFinding>(it)
                    } ?: throw Stale()
                    val criteria = if (unit?.kind == StudyKind.VIDEO) finding.rule else "以两侧样例的人工标定为准"
                    rules += PreferenceRule("threshold",pair.scope,criteria,emptyList(),emptyList(),
                        emptyList(),emptyList(),emptyList(),emptyList(),insufficientEvidence=true)
                }
            }
            val ordinaryHashes = sourceCases.values.filter { !it.thresholdDecisions.isNullOrEmpty() }
                .associate { it.id to it.stamp(includeThreshold = false).contentHash }
            db.withTransaction {
                validate()
                val versionSources = manifest.copy(ordinaryCaseHashes = ordinaryHashes,
                    thresholdReferenceHashes = if (unit != null) manifest.thresholdReferenceHashes
                        else manifest.thresholdReferenceHashes ?: repository.versionSources.thresholdReferences())
                dao.saveProfile(AiPreferenceRuleProfileEntity(runId = id, status = "DRAFT", rulesJson = PreferenceJson.encode(rules),
                    manifestJson = PreferenceJson.encode(versionSources), overridesJson = PreferenceJson.encode(overrides),
                    coverageJson = PreferenceJson.encode(coverage), createdAtMillis = System.currentTimeMillis(), activatedAtMillis = null))
                status("READY_FOR_REVIEW")
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { db.withTransaction {
                dao.finishRunningNodes(id, "UNCERTAIN")
                val userCancelled = cancelledByUser()
                val message = if (!userCancelled) "学习服务已中断，完成的批次已保留。" else ""
                val billing = if (dao.hasUncertainNode(id)) "请求可能已计费，请确认后重试。" else ""
                status(if (userCancelled) "CANCELLED" else "INTERRUPTED", (message + billing).ifEmpty { null })
            } }
            throw cancelled
        } catch (error: Exception) {
            db.withTransaction {
                val uncertain = error is Uncertain || error is RequestTimedOut || error is Stale
                dao.finishRunningNodes(id, if (uncertain) "UNCERTAIN" else "FAILED")
                when (error) {
                    is Stale -> status("STALE", error.message)
                    is Uncertain -> status("INTERRUPTED", error.message)
                    is RequestTimedOut -> status("FAILED", error.message)
                    is Failed -> status("FAILED", error.messageForUser)
                    else -> status("FAILED", "学习处理异常 · ${current?.stage ?: "本地资料"} · ${error.javaClass.simpleName}")
                }
            }
        }
    }

    private fun selectRepresentatives(
        candidates: List<String>, positiveIds: List<String>, negativeIds: List<String>, evidenceIds: List<String>,
    ): List<String> {
        val evidence = evidenceIds.toSet()
        val positive = positiveIds.toSet()
        val negative = negativeIds.toSet()
        val ranked = candidates.distinct().sortedByDescending { it in evidence }
        val counterexamples = ranked.filter { it in negative }.take(2)
        val examples = ranked.filter { it in positive && it !in counterexamples }.take(2)
        return (counterexamples + examples + ranked).distinct().take(PreferenceLearningPolicy.MAX_REPRESENTATIVES)
    }

    private companion object {
        const val LOG_TAG = "PreferenceLearning"
    }
}
