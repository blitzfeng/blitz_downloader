package com.blitz.downloader.data

import android.util.Log
import androidx.room.withTransaction
import com.blitz.downloader.data.db.AiPreferenceNodeEntity
import com.blitz.downloader.data.db.AiPreferenceRuleProfileEntity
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
            val configured = providerResolver()
            if (configured.isEmpty() || plan.any { target -> configured.none { it.providerId == target.providerId && it.modelId == target.modelId } }) {
                throw Stale()
            }
            return sources
        }

        suspend fun checkpoint(
            node: AiPreferenceNodeEntity,
            stage: String,
            request: () -> PreferenceLearningRequest,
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
            val attempts = mutableListOf<Map<String, Any?>>()
            val phase = if (stage == "MERGING") "合并" else "提炼"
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
                val failureDetail = providerError?.failureDetail
                Log.i(LOG_TAG, "请求结束 run=$id stage=$stage provider=${target.providerId} networkMs=$elapsedMillis result=${errorType ?: "OK"}")
                attempts += mapOf("provider" to target.providerId, "model" to target.modelId,
                    "elapsedMs" to elapsedMillis,
                    "usage" to (response?.getOrNull()?.diagnostics ?: providerError?.diagnostics)?.tokenUsage,
                    "errorType" to errorType, "failureDetail" to failureDetail)
                if (error == null && response != null) {
                    result = derive(response.getOrThrow().rules)
                    break
                }
                dao.saveNode(active.copy(diagnosticsJson = PreferenceJson.encode(attempts)))
                if (error is RequestTimedOut) throw error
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

        try {
            val manifest = validate()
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
                    check(text.preferenceBytes() <= PreferenceLearningPolicy.MAX_TEXT_BYTES)
                    PreferenceLearningRequest(text, images)
                }) { rules ->
                    val tagIds = leaf.tags.map { it.id }.toSet()
                    val derived = rules.map { rule ->
                        require(rule.tagIds.all { it in tagIds } &&
                            rule.sourceNodeIds.all { it == node.nodeId } &&
                            rule.representativeCaseIds.all { it in leaf.caseIds }) { "模型引用了批次外的来源" }
                        val related = leaf.parts.filter { part ->
                            if (rule.scope == "threshold") part.thresholdDecisions.orEmpty().any(rule::covers)
                            else part.decisions.isNotEmpty() && (rule.scope == "global" ||
                                part.caseId in rule.representativeCaseIds ||
                                part.decisions.any { it.tagId in rule.tagIds } || part.currentTagIds.any { it in rule.tagIds })
                        }.map { it.caseId }.distinct()
                        require(related.isNotEmpty()) { "规则没有关联案例" }
                        require(rule.scope != "threshold" || rule.representativeCaseIds.all { it in related }) {
                            "夯规则引用了其他属性的案例"
                        }
                        Derived(rule.copy(sourceNodeIds = listOf(node.nodeId)), related, evidenceIds.intersect(related.toSet()).sorted())
                    }
                    Checkpoint(leaf.caseIds, derived)
                }
                result.derived.forEach { groups.getOrPut(it.rule.scopeKey, ::mutableListOf).add(node.nodeId to it) }
            }

            val tags = db.tagDao().getAllEntities()
            val excludedTagIds = manifest.excludedTagIds.orEmpty()
            val sourceCases = manifest.cases.associate {
                it.id to (repository.cases.get(it.id, tags) ?: throw Stale())
            }
            val allCases = sourceCases.mapValues { (_, case) -> case.inLearningScope(excludedTagIds) ?: throw Stale() }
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
                        val result = checkpoint(node, "MERGING", { PreferenceLearningRequest(text, merging = true) }) { rules ->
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
            check(finished.isNotEmpty()) { "学习返回空规则，无法生成草稿" }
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
            val rules = generatedRules + retained
            val ordinaryHashes = sourceCases.values.filter { !it.thresholdDecisions.isNullOrEmpty() }
                .associate { it.id to it.stamp(includeThreshold = false).contentHash }
            db.withTransaction {
                validate()
                val versionSources = manifest.copy(ordinaryCaseHashes = ordinaryHashes,
                    thresholdReferenceHashes = manifest.thresholdReferenceHashes ?: repository.versionSources.thresholdReferences())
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
                    else -> status("FAILED", "学习资料或模型输出不符合要求")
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
