package com.blitz.downloader.data

import com.blitz.downloader.model.CompositeScope
import com.blitz.downloader.llm.providers.CompositeProtocol
import com.blitz.downloader.llm.providers.CompositeResult

import androidx.room.withTransaction
import android.content.Context
import android.util.Log
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.ConfirmedFeedbackRow
import com.blitz.downloader.data.db.VideoAiAnalysisEntity
import com.blitz.downloader.data.db.thresholdScopeIds
import com.blitz.downloader.data.db.VideoTagFeedbackEntity
import com.blitz.downloader.data.db.VideoVisualFeatureEntity
import com.blitz.downloader.llm.withFailure
import com.blitz.downloader.llm.AiAnalysisLogEntry
import com.blitz.downloader.llm.AiPreparationTracker
import com.blitz.downloader.llm.AiRequestPersonalization
import kotlinx.coroutines.CancellationException
import com.blitz.downloader.llm.AiAnalysisLogFormatter
import com.blitz.downloader.llm.AiAnalysisLogStatus
import com.blitz.downloader.llm.AiAnalysisLogStore
import com.blitz.downloader.llm.FewShotExample
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.llm.LlmProvider
import com.blitz.downloader.llm.MultimodalEvidenceSample
import com.blitz.downloader.llm.TagSuggestionRequestBuilder
import com.blitz.downloader.llm.VisualFeatureProfile
import com.blitz.downloader.llm.providers.GeminiProvider
import com.blitz.downloader.llm.providers.OpenAiProvider
import com.blitz.downloader.llm.requestInPriorityOrder
import com.blitz.downloader.config.AiConnectionConfig
import com.blitz.downloader.config.AiService
import com.blitz.downloader.util.EvidenceFileManager
import com.blitz.downloader.util.VideoFrameExtraction
import com.blitz.downloader.util.VideoFrameExtractor
import com.blitz.downloader.util.FramePickStore
import com.google.gson.Gson
import android.net.Uri
import java.util.UUID
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import com.blitz.downloader.llm.TagChangeSuggestion
import com.blitz.downloader.llm.TagChangeSuggestions
import com.blitz.downloader.llm.LlmResponseException

/**
 * AI 建议标签的编排层：组装请求 → 调用 [LlmProvider] → 按标签词表过滤幻觉 → 落库分析记录/
 * 视觉证据 → （用户确认后）写入逐标签反馈 → 触发 [com.blitz.downloader.data.db.TagPreferenceDao]
 * 重算 → 视情况刷新 [com.blitz.downloader.data.db.PreferenceProfileEntity]。
 *
 * 每次操作捕获所选服务配置，通过 [LlmProvider] 复用 Gemini / Vertex AI 协议实现。
 */
class AiTagSuggestionRepository(context: Context, private val providerFor: (AiConnectionConfig) -> LlmProvider = {
    if (it.service == AiService.OPENAI) OpenAiProvider(it, files = OpenAiAssets.get(context)) else GeminiProvider(it)
}) {

    private val appContext = context.applicationContext
    private val db = AppDatabase.getInstance(appContext)
    private val videoAiAnalysisDao = db.videoAiAnalysisDao()
    private val videoVisualFeatureDao = db.videoVisualFeatureDao()
    private val videoTagFeedbackDao = db.videoTagFeedbackDao()
    private val tagPreferenceDao = db.tagPreferenceDao()
    private val aiReferenceDao = db.aiReferenceDao()
    private val preferenceRepository by lazy { (appContext as? com.blitz.downloader.BlitzApp)?.aiPreferenceRepository ?: AiPreferenceRepository(appContext, db) }

    private val videoTagRepository = VideoTagRepository(appContext, db)
    private fun configuredProviders(): List<LlmProvider> = AppSettings.getAiConnections(appContext)
        .filter { it.validationError == null }
        .map(providerFor)
    private val gson = Gson()
    private val frameExtraction = Semaphore(1)
    private val thresholdLoader = TagThresholdSuggestionLoader(appContext, db)

    /** 设置页「测试连接」按钮用：只验证 Key/网络/模型可用，不组装标签词表、不落库。 */
    suspend fun testConnection(): Result<String> = configuredProviders().firstOrNull()?.testConnection()
        ?: Result.failure(IllegalStateException("请先在设置中配置 AI 服务"))

    suspend fun tagChangesForAnalyses(ids: List<Long>): Map<Long, List<TagChangeSuggestion>> {
        val analyses = ids.distinct().chunked(900).flatMap { videoAiAnalysisDao.getByIds(it) }
        val tags = videoTagRepository.getAvailableTagEntities()
        val names = tags.filterNot { it.categoryOnly }.associate { it.id to it.tagName }
        return analyses.associate { analysis ->
            val candidates = SuggestedTagCodec.decode(analysis.suggestedTagIds).values.mapNotNull { detail ->
                val name = names[detail.tagId] ?: return@mapNotNull null
                com.blitz.downloader.llm.TagCandidate(
                    detail.tagId, detail.confidence ?: 0f, tagName = name,
                    action = detail.action, replacesTagIds = detail.replacesTagIds, changeReason = detail.changeReason,
                    coexistingTagIds = detail.coexistingTagIds, thresholdTagId = detail.thresholdTagId,
                )
            }
            analysis.id to TagChangeSuggestions.describe(candidates, tags)
        }
    }

    internal val historyImages by lazy { HistoryImageAudit(appContext, db) }
    fun observeReferenceRows() = historyImages.visibleRows()

    suspend fun referenceAuthor(awemeId: String) = db.downloadedVideoDao().getByAwemeId(awemeId)

    /** 参考资格与旧摘要在同一事务内变更，真实反馈和标签统计保持原样。 */
    suspend fun setReferencesExcluded(awemeIds: Collection<String>, excluded: Boolean) {
        db.withTransaction {
            aiReferenceDao.setExcluded(awemeIds.toList(), excluded, System.currentTimeMillis())
            if (excluded) AppSettings.resetThreads(appContext)
            if (excluded) PreferenceSourceInvalidation(db).casesChanged(awemeIds.toSet())
        }
    }

    data class SuggestionOutcome(
        val analysisId: Long,
        val visualFeatureProfile: VisualFeatureProfile,
        val candidateTagIds: List<Long>,
        val candidateTagNames: List<String> = emptyList(),
        val tagChanges: List<TagChangeSuggestion> = emptyList(),
        val examinedThresholdTags: List<String> = emptyList(),
        val needsThresholdReview: Boolean = false,
    )

    /**
     * 发起一次 AI 建议标签请求并落库分析记录。
     *
     * @param videoUri 本地已下载的 mp4；`null` 或文件不存在时只用封面图（[VideoFrameExtractor]
     *   自身也会在文件缺失时返回空列表，这里允许调用方直接传 `null` 跳过一次无意义的文件系统访问）。
     * @param coverBytes 封面图 JPEG 字节，调用方负责读取（不同来源——本地文件/网络图——由调用方决定）。
     */
    suspend fun requestSuggestion(
        awemeId: String,
        secUserId: String,
        desc: String,
        coverBytes: ByteArray,
        videoUri: Uri?,
        authorName: String = "",
        existingTagNames: Set<String>? = null,
        batchId: String = "",
    ): Result<SuggestionOutcome> {
        val logId = UUID.randomUUID().toString()
        val startTime = System.currentTimeMillis()
        val preparation = AiPreparationTracker()
        AiAnalysisLogStore.addEntry(AiAnalysisLogEntry(logId, awemeId, authorName, desc.ifBlank { awemeId }, desc, startTime))
        return try {
            prepareSuggestion(awemeId, secUserId, desc, coverBytes, videoUri, authorName,
                existingTagNames, logId, startTime, preparation,batchId)
        } catch (error: Exception) {
            AiAnalysisLogStore.updateEntry(logId) {
                it.withFailure(error, System.currentTimeMillis() - startTime)
                    .copy(preparation = it.preparation ?: preparation.finish(failed = true))
            }
            if (error is CancellationException) throw error
            Result.failure(error)
        }
    }

    private suspend fun prepareSuggestion(
        awemeId: String, secUserId: String, desc: String, coverBytes: ByteArray, videoUri: Uri?,
        authorName: String, existingTagNames: Set<String>?, logId: String, startTime: Long,
        preparation: AiPreparationTracker, batchId: String,
    ): Result<SuggestionOutcome> {
        val mode = ThresholdReviewQueue.mode(appContext,batchId)
        val providers = configuredProviders()
        preparation.enter("本地标签及已有标签读取")
        val resolvedAuthorName = authorName.ifBlank {
            db.downloadedVideoDao().getByAwemeId(awemeId)?.userName.orEmpty()
        }
        val videoTitle = when {
            resolvedAuthorName.isNotBlank() && desc.isNotBlank() -> "$resolvedAuthorName - $desc"
            resolvedAuthorName.isNotBlank() -> resolvedAuthorName
            desc.isNotBlank() -> desc
            else -> awemeId
        }

        // 自动补齐尚未分配数值标识（id == 0）的历史标签，确保所有标签都有唯一 id
        val tags = db.withTransaction {
            videoTagRepository.backfillTagIds()
            videoTagRepository.getAvailableTagEntities()
        }
        if (tags.isEmpty()) {
            val err = IllegalStateException("没有可用标签，无法发起 AI 建议")
            throw err
        }
        val tagByName = tags.associateBy { it.tagName }
        val tagById = tags.filter { it.id > 0 }.associateBy { it.id }
        val currentTagNames = existingTagNames ?: videoTagRepository.getTagsForVideo(awemeId).toSet()

        val coverImage = ImagePart(jpegBytes = coverBytes, hasFace = false)

        preparation.enter("偏好版本及历史资料读取")
        val threshold = AppSettings.getHighFrequencyTagThreshold(appContext)
        val authorProfile = videoTagRepository.getAuthorProfileForAi(secUserId, threshold, tagByName)
        val preference = preferenceRepository.context(awemeId, tags, currentTagNames,
            authorProfile?.topTags.orEmpty().map { it.tagName }.toSet()) {
            preparation.enter("规则与文本案例选择")
        }
        val preferenceProfileText = preference?.text?.takeIf { it.isNotEmpty() } ?: preferenceRepository.compatibleLegacySummary()
        preparation.enter("夯门槛样例读取")
        var compositeSkip="夯标签不可用"
        val openAiFirst = providers.firstOrNull()?.providerId == "openai"
        val thresholdReferences = frameExtraction.withPermit {
            thresholdLoader.load(awemeId, tags, preference,openAi=openAiFirst,composite=openAiFirst && mode.composite>0,existing=currentTagNames,skip={ compositeSkip=it })
        }

        preparation.enter("抽帧名额等待")
        val extraction = frameExtraction.withPermit {
            preparation.enter(null)
            coroutineContext.ensureActive()
            val active = coroutineContext
            videoUri?.let {
                VideoFrameExtractor.extractForAnalysis(appContext, it, thresholdReferences.isNotEmpty(), preparation::enter,
                    FramePickStore(appContext, awemeId).load(it)) { active.ensureActive() }
            } ?: VideoFrameExtraction()
        }
        preparation.enter(null)
        coroutineContext.ensureActive()
        val keyFrames = VideoFrameExtractor.uniqueRequestFrames(coverImage, extraction.frames)

        val multimodalEvidenceSamples = if (preference?.text.isNullOrEmpty() && secUserId.isNotBlank()) {
            getMultimodalEvidenceSamplesForAuthor(secUserId, tagById)
        } else {
            emptyList()
        }

        preparation.enter("请求组装及编码")
        val request = TagSuggestionRequestBuilder.build(
            coverImage = coverImage,
            keyFrames = keyFrames,
            desc = desc,
            tags = tags,
            authorProfile = authorProfile,
            preferenceProfileText = preferenceProfileText,
            fewShotExamples = emptyList(),
            multimodalEvidenceSamples = multimodalEvidenceSamples,
            existingTagNames = currentTagNames,
            preferenceTextExamples = preference?.examples.orEmpty(),
        ).copy(
            thresholds = thresholdReferences,
            commonThresholdRules = AppSettings.getCommonThresholdRules(appContext),
            focusIds = TagSuggestionRequestBuilder.focusIds(tags, AppSettings.focus(appContext)),
        )

        val faceCount = keyFrames.count { it.hasFace }
        val framesSummary = buildString {
            append("封面 1 张，关键帧 ${keyFrames.size} 张 (含人脸 $faceCount 张)")
            if (videoUri != null) {
                val requestDuplicates = extraction.frames.size - keyFrames.size
                append("，解码 ${extraction.decodedCount} 张、候选去重 ${extraction.duplicateCount} 张")
                append("、补帧尝试 ${extraction.fallbackAttempts} 次、发送前去重 $requestDuplicates 张")
            }
            if (thresholdReferences.isNotEmpty()) {
                append("，夯门槛样例 ${thresholdReferences.sumOf { 2 + it.supplements.size }} 张")
                append("（${thresholdReferences.joinToString("、") { it.ordinaryTagName }}）")
            }
        }
        val vocabSummary = AiAnalysisLogFormatter.formatVocabulary(request.tagVocabulary)
        val authorTagsSummary = if (authorProfile != null && authorProfile.topTags.isNotEmpty()) {
            "已下载 ${authorProfile.sampleCount} 个视频，高频标签: " + authorProfile.topTags.joinToString("、") { tag ->
                val ratioText = tag.ratio?.let { "占比 ${(it * 100).toInt()}%" } ?: "${tag.count}次"
                "${tag.tagName} ($ratioText)"
            }
        } else {
            "无（已开启的分类中没有达到高频阈值的标签）"
        }

        val evidenceSamplesSummary = if (multimodalEvidenceSamples.isNotEmpty()) {
            val acceptedCount = multimodalEvidenceSamples.count { it.acceptedTagNames.isNotEmpty() }
            val rejectedCount = multimodalEvidenceSamples.count { it.rejectedTagNames.isNotEmpty() }
            val sampleDetails = multimodalEvidenceSamples.mapIndexed { idx, s ->
                val actions = mutableListOf<String>()
                if (s.acceptedTagNames.isNotEmpty()) actions.add("采纳 [${s.acceptedTagNames.joinToString("、")}]")
                if (s.rejectedTagNames.isNotEmpty()) actions.add("拒绝 [${s.rejectedTagNames.joinToString("、")}]")
                val imgNote = if (s.evidenceImage != null) " (附参考图)" else ""
                val descSnippet = if (s.desc.isNotBlank()) " - 文案「${s.desc.take(25)}」" else ""
                "  • 样例 ${idx + 1}: ${actions.joinToString("; ")}$imgNote$descSnippet"
            }.joinToString("\n")
            "共 ${multimodalEvidenceSamples.size} 条 (采纳 $acceptedCount 条, 拒绝 $rejectedCount 条):\n$sampleDetails"
        } else {
            "无 (该作者暂无历史采纳/拒绝参考样例)"
        }

        val promptSummary = buildString {
            append("目标：按五个视觉维度提供证据，并从词表中选择候选标签。\n")
            if (desc.isNotBlank()) append("文案：$desc\n")
            if (authorProfile != null && authorProfile.topTags.isNotEmpty()) {
                val tagsText = authorProfile.topTags.joinToString("、") { tag ->
                    val ratioText = tag.ratio?.let { "${(it * 100).toInt()}%" } ?: "${tag.count}次"
                    "${tag.tagName}($ratioText)"
                }
                append("作者高频标签：$tagsText\n")
            }
            if (multimodalEvidenceSamples.isNotEmpty()) {
                append("历史审核参考：共 ${multimodalEvidenceSamples.size} 条样例\n")
            }
            append("候选词表：共 ${request.tagVocabulary.size} 个标签")
        }

        val authorTagsJsonList = authorProfile?.topTags?.map { tag ->
            val ratioText = tag.ratio?.let { "${(it * 100).toInt()}%" } ?: "${tag.count}次"
            mapOf("tagName" to tag.tagName, "count" to tag.count, "ratio" to ratioText)
        } ?: emptyList()

        val evidenceSamplesJsonList = multimodalEvidenceSamples.mapIndexed { idx, s ->
            mapOf(
                "sampleIndex" to idx + 1,
                "desc" to s.desc,
                "acceptedTags" to s.acceptedTagNames,
                "rejectedTags" to s.rejectedTagNames,
                "hasEvidenceImage" to (s.evidenceImage != null),
            )
        }

        val redactedRequestJson = buildString {
            append("{\n")
            append("  \"promptTarget\": \"五个视觉维度证据 + 词表候选推荐\",\n")
            append("  \"existingTags\": ${gson.toJson(request.existingTags)},\n")
            if (resolvedAuthorName.isNotBlank()) {
                append("  \"authorName\": \"${resolvedAuthorName.replace("\"", "\\\"")}\",\n")
            }
            append("  \"videoDesc\": \"${desc.replace("\"", "\\\"")}\",\n")
            append("  \"authorHighFreqTags\": ${gson.toJson(authorTagsJsonList)},\n")
            append("  \"multimodalEvidenceSamples\": ${gson.toJson(evidenceSamplesJsonList)},\n")
            append("  \"framesSummary\": \"$framesSummary\",\n")
            append("  \"tagVocabularyCount\": ${request.tagVocabulary.size}\n")
            append("}")
        }

        val promptText = TagSuggestionRequestBuilder.buildTagSuggestionPrompt(request)
        val fullPrompt = if (multimodalEvidenceSamples.isNotEmpty()) {
            buildString {
                appendLine(promptText)
                appendLine()
                appendLine("【同作者历史审核参考样例（包含用户曾采纳与拒绝的标签及对应依据图，仅作风格参考，不要据此给当前视频打标）】：")
                multimodalEvidenceSamples.forEachIndexed { idx, sample ->
                    append("历史参考案例 ${idx + 1}：")
                    if (sample.desc.isNotBlank()) append("文案「${sample.desc}」；")
                    if (sample.acceptedTagNames.isNotEmpty()) append("用户曾采纳标签：${sample.acceptedTagNames.joinToString("、")}；")
                    if (sample.rejectedTagNames.isNotEmpty()) append("用户曾拒绝标签：${sample.rejectedTagNames.joinToString("、")}；")
                    if (sample.evidenceImage != null) append("（含参考依据图）")
                    appendLine()
                }
                appendLine("【以下是当前需要分析的新视频，候选标签的 evidenceFrames 序号仅针对待分析图片】")
            }
        } else {
            promptText
        }

        AiAnalysisLogStore.updateEntry(logId) { entry ->
            entry.copy(
                authorName = resolvedAuthorName,
                videoTitle = videoTitle,
                requestPrompt = promptSummary,
                fullPrompt = fullPrompt,
                requestAuthorTagsSummary = authorTagsSummary,
                requestEvidenceSamplesSummary = evidenceSamplesSummary,
                requestFramesSummary = framesSummary,
                requestVocabularySummary = vocabSummary,
                rawRequestBody = AiAnalysisLogFormatter.formatJson(redactedRequestJson),
                personalization = AiRequestPersonalization(preference?.version, preference?.selected.orEmpty(),
                    preference?.omitted.orEmpty(), 1 + keyFrames.size,
                    multimodalEvidenceSamples.count { it.evidenceImage != null },
                    preference?.examples?.size ?: multimodalEvidenceSamples.count { it.evidenceImage == null }),
            )
        }

        val attempts = mutableListOf<String>()
        var wire = emptyList<com.blitz.downloader.llm.WirePart>()
        var output = ""
        val measuredRequest = request.copy(onOpenAiUsage = { usage ->
            AiAnalysisLogStore.updateEntry(logId) { it.copy(openAiUsage = it.openAiUsage + usage) }
        }, capture = { parts, text ->
            wire = parts
            output = text
        }, onNetworkUpdate = { metrics ->
            AiAnalysisLogStore.updateEntry(logId) { entry ->
                entry.copy(preparation = entry.preparation ?: preparation.finish(),
                    networkRequests = entry.networkRequests.filterNot { it.id == metrics.id } + metrics)
            }
        })
        var sent = measuredRequest
        var sources = emptyMap<Long,String>()
        val (llmProvider, response) = providers.requestInPriorityOrder { provider ->
            attempts += "${provider.providerId} · ${provider.modelId}"
            sent = if (provider.providerId == "openai") frameExtraction.withPermit {
                val groups = if (openAiFirst) thresholdReferences else thresholdLoader.load(awemeId,tags,preference,openAi=true,composite=mode.composite>0,existing=currentTagNames,skip={ compositeSkip=it })
                val enhanced = OpenAiThresholdFrames.enhance(appContext,db,groups,preference)
                if (mode.auto) sources = enhanced.filter { it.ordinaryTagId>0 }.associate { group ->
                    group.ordinaryTagId to ThresholdReviewQueue.fingerprint(db,awemeId,group.ordinaryTagId)
                }
                measuredRequest.copy(thresholds = enhanced,compositeMode=if(enhanced.any { CompositeScope.isGroup(it.ordinaryTagId) }) mode.composite else 0)
            } else if (openAiFirst) frameExtraction.withPermit {
                measuredRequest.copy(thresholds=thresholdLoader.load(awemeId,tags,preference))
            } else measuredRequest
            provider.generateTagSuggestion(sent)
        }.getOrElse { err ->
            val durationMs = System.currentTimeMillis() - startTime
            AiAnalysisLogStore.updateEntry(logId) {
                it.withFailure(err, durationMs).copy(preparation = it.preparation ?: preparation.finish(failed = true))
            }
            return Result.failure(err)
        }

        // 解析建议结果，并根据 parentId / parentTagName 在本地自动继承与补齐父标签
        val latestTags = videoTagRepository.getAvailableTagEntities()
        var composite:CompositeResult?=null
        val (deduplicatedCandidates, candidateNotes) = runCatching {
            val requestedIds = request.tagVocabulary.mapTo(mutableSetOf()) { it.tagId }
            val allowedTags = latestTags.map { tag ->
                if (tag.id in requestedIds) tag else tag.copy(enableAi = false)
            }
            val resolved = TagSuggestionRequestBuilder.resolveCandidatesWithParentHierarchy(response.candidates, allowedTags)
            val categoryOnlyNames = latestTags.filter { it.categoryOnly }.mapTo(mutableSetOf()) { it.tagName }
            val existing = currentTagNames - categoryOnlyNames
            val existingIds = latestTags.filter { it.tagName in existing }.mapTo(mutableSetOf()) { it.id }
            val repaired = TagChangeSuggestions.repairInvalidReplacements(resolved, latestTags, existing)
            val checked = TagChangeSuggestions.checkThreshold(repaired.candidates, sent, existingIds)
            val valid=TagChangeSuggestions.validate(checked, latestTags, existing)
            val (merged,result)=CompositeProtocol.merge(sent,response.composite,valid,existingIds,
                allowedTags.filter { it.enableAi && !it.categoryOnly }.map { it.id }.toSet()
                    .intersect(existingIds + response.candidates.map { it.tagId }))
            if(llmProvider.providerId=="openai" && mode.composite>0)
                composite=if(result==null) CompositeResult(mode.composite,problem=compositeSkip) else {
                    val versions=result.scope?.let { preference?.compositeVersions?.get(it) }.orEmpty().takeIf {
                        sent.thresholds.any { it.ordinaryTagId==result.scope && !it.preferenceRule.isNullOrBlank() }
                    }.orEmpty()
                    result.copy(version=versions.lastOrNull(),versions=versions)
                }
            merged to repaired.notes
        }.getOrElse { error ->
            val failure = response.diagnostics?.let { LlmResponseException(error.message.orEmpty(), it) } ?: error
            AiAnalysisLogStore.updateEntry(logId) { it.withFailure(failure, System.currentTimeMillis() - startTime) }
            return Result.failure(failure)
        }

        // 持久化请求中的关键证据帧（每视频最多 MAX_EVIDENCE_PER_VIDEO 张）
        val referencedFrameIndices = deduplicatedCandidates
            .flatMap { it.evidenceFrames }
            .distinct()
            .take(EvidenceFileManager.MAX_EVIDENCE_PER_VIDEO)
            .ifEmpty { listOf(0) }

        val frameIndexToPath = mutableMapOf<Int, String>()
        for (idx in referencedFrameIndices) {
            val image = if (idx == 0) request.coverImage else request.keyFrames.getOrNull(idx - 1)
            val rawBytes = image?.jpegBytes ?: continue
            val savedPath = EvidenceFileManager.saveDownscaledEvidenceFrame(
                awemeId = awemeId,
                frameIndex = idx,
                rawJpegBytes = rawBytes,
            )
            if (savedPath != null) {
                frameIndexToPath[idx] = savedPath
            }
        }

        // 建立各候选标签与证据帧的关联映射
        val tagIdToEvidencePath = deduplicatedCandidates.associate { candidate ->
            val path = candidate.evidenceFrames.firstNotNullOfOrNull { frameIndexToPath[it] }
                ?: frameIndexToPath[0]
                ?: ""
            candidate.tagId to path
        }

        Log.i(TAG, "[$awemeId] AI 建议标签结果: ${deduplicatedCandidates.map { "${it.tagName}(${it.confidence})" }}")

        val now = System.currentTimeMillis()
        val durationMs = now - startTime
        AiAnalysisLogStore.updateEntry(logId) {
            it.copy(
                status = AiAnalysisLogStatus.SUCCESS,
                preparation = it.preparation ?: preparation.finish(),
                durationMs = durationMs,
                suggestedTags = deduplicatedCandidates,
                candidateNotes = candidateNotes,
                visualFeatureProfile = response.visualFeatureProfile,
                rawResponseBody = response.diagnostics?.rawResponseBody
                    ?: AiAnalysisLogFormatter.formatJson(gson.toJson(response)),
                tokenUsage = response.diagnostics?.tokenUsage,
            )
        }

        val singleGroups=sent.thresholds.filter { it.ordinaryTagId>0 }
        val examinedTagIds = singleGroups.map { it.ordinaryTagId }
        val audit = if (llmProvider.providerId=="openai" && (sent.thresholds.isNotEmpty() || composite!=null)) {
            com.blitz.downloader.llm.providers.BorderlineProtocol.evaluate(response.borderlineThresholds,
                singleGroups.associate { it.ordinaryTagId to it.ordinaryTagName },sent.thresholds.firstOrNull()?.modifierTagId ?: 0L,
                latestTags.filter { it.tagName in currentTagNames }.map { it.id }.toSet(),
                deduplicatedCandidates,sent.keyFrames.size,mode.radius).copy(composite=composite)
        } else null
        val thresholdNotes = audit?.let { listOfNotNull(it.summary(),composite?.detail()) + it.grades.map { grade -> grade.detail() } }.orEmpty()
        val uuid = newUuid()
        val analysisId = videoAiAnalysisDao.insert(
            VideoAiAnalysisEntity(
                awemeId = awemeId,
                provider = llmProvider.providerId,
                model = llmProvider.modelId,
                profileVersion = PROFILE_SCHEMA_VERSION,
                suggestedTagIds = SuggestedTagCodec.encode(deduplicatedCandidates, tagIdToEvidencePath),
                succeeded = true,
                createdAtMillis = now,
                examinedThresholdTagIds = examinedTagIds.joinToString(","),
                analysisUuid = uuid,
                thresholdAudit = audit?.let { gson.toJson(it) },
            ),
        )
        videoVisualFeatureDao.insert(
            VideoVisualFeatureEntity(
                analysisId = analysisId,
                awemeId = awemeId,
                profileJson = gson.toJson(response.visualFeatureProfile),
                createdAtMillis = now,
            ),
        )

        val archived = runCatching {
            DiagnosticStorage.capture(appContext, uuid, awemeId, llmProvider.providerId, llmProvider.modelId,
                sent, preference, wire, output, response, deduplicatedCandidates, candidateNotes + thresholdNotes, attempts)
        }.isSuccess
        AiAnalysisLogStore.updateEntry(logId) { it.copy(analysisId = analysisId,
            fullPrompt = if (llmProvider.providerId == "openai") wire.mapNotNull { part -> part.text }.joinToString("\n") else it.fullPrompt,
            candidateNotes = candidateNotes + thresholdNotes + sent.thresholds.flatMap { group -> group.sequence.map { "门槛参考 · ${it.first}" } } + if (archived) emptyList() else listOf("诊断资料未归档，请进入漏判诊断检查权限并重试")) }
        if (audit!=null) {
            try {
                val near = audit.queue()
                val first = near.firstOrNull()?.takeUnless { composite?.suggested==true }
                val overall=audit.composite
                if(first==null && overall?.near(mode.radius)==true && overall.mode==2 &&
                    com.blitz.downloader.model.ThresholdComparison.MODIFIER !in currentTagNames) {
                    db.thresholdVideoDao().insert(com.blitz.downloader.data.db.ThresholdVideoCheck(analysisId,awemeId,batchId,
                        overall.scope ?: CompositeScope.KEY,overall.scopeName ?: CompositeScope.NAME,"",false,false,"请人工判断",overall.detail()))
                }
                if (first != null) ThresholdReviewQueue.enqueue(appContext,db,analysisId,awemeId,batchId,mode,logId,
                    sent,near,preference?.version,sources[first.tagId] ?: "")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { AiAnalysisLogStore.updateEntry(logId) { it.copy(candidateNotes=it.candidateNotes+"临界复核不可用，请人工判断") } }
        }
        return Result.success(
            SuggestionOutcome(
                analysisId = analysisId,
                visualFeatureProfile = response.visualFeatureProfile,
                candidateTagIds = deduplicatedCandidates.map { it.tagId },
                candidateTagNames = deduplicatedCandidates.map { it.tagName },
                tagChanges = TagChangeSuggestions.describe(deduplicatedCandidates, latestTags),
                needsThresholdReview = audit?.selected()?.isNotEmpty() == true ||
                    (composite?.mode==2 && composite?.near(mode.radius)==true),
                examinedThresholdTags = examinedTagIds.mapNotNull { id ->
                    latestTags.firstOrNull { it.id == id && it.enableAi && !it.categoryOnly }?.tagName
                },
            ),
        )
    }

    /**
     * 用户确认（或批量分组确认）完成后调用：对比 [analysisId] 对应的原始建议集合与
     * [confirmedTagIds]（该视频此刻实际持有的标签 id 集合），按 design.md Decision 7 规则
     * 分类写入 [VideoTagFeedbackEntity]（`ACCEPTED`/`REJECTED`/`MISSED`），随后触发
     * [com.blitz.downloader.data.db.TagPreferenceDao] 重算。
     *
     * `analysisId` 查不到对应分析记录时静默返回，不抛异常——理论上不应发生（结果契约保证
     * 只有真正发起过建议才会带这个 id），但防御性处理优于崩溃。
     */
    suspend fun recordFeedback(
        analysisId: Long, confirmedTagIds: Set<Long>, @Suppress("UNUSED_PARAMETER") refreshProfile: Boolean = false,
        excludeThresholdModifier: Boolean = false,
    ) = db.withTransaction {
        val analysis = videoAiAnalysisDao.getById(analysisId) ?: return@withTransaction
        val tags = videoTagRepository.getAvailableTagEntities()
        val excludedIds = tags.filter { it.categoryOnly }.mapTo(mutableSetOf()) { it.id }
        val decoded = SuggestedTagCodec.decode(analysis.suggestedTagIds)
        // 门槛分析的夯反馈由带属性的案例承载。
        excludedIds += decoded.values.filter { it.thresholdTagId != null }.map { it.tagId }
        if (excludeThresholdModifier || analysis.thresholdAudit!=null || analysis.thresholdScopeIds().isNotEmpty()) {
            tags.firstOrNull { it.tagName == "夯" }?.let { excludedIds += it.id }
        }
        val suggested = decoded.filterKeys { it !in excludedIds }
        val confirmed = confirmedTagIds - excludedIds
        val now = System.currentTimeMillis()

        val rows = mutableListOf<VideoTagFeedbackEntity>()
        for ((tagId, detail) in suggested) {
            val kind = if (tagId in confirmed) AiTagFeedbackKind.ACCEPTED else AiTagFeedbackKind.REJECTED
            rows += VideoTagFeedbackEntity(
                awemeId = analysis.awemeId,
                analysisId = analysisId,
                tagId = tagId,
                kind = kind,
                confidence = detail.confidence,
                evidenceImagePath = detail.evidencePath,
                createdAtMillis = now,
            )
        }
        for (tagId in confirmed - suggested.keys) {
            rows += VideoTagFeedbackEntity(
                awemeId = analysis.awemeId,
                analysisId = analysisId,
                tagId = tagId,
                kind = AiTagFeedbackKind.MISSED,
                confidence = null,
                evidenceImagePath = null,
                createdAtMillis = now,
            )
        }
        videoTagFeedbackDao.deleteByAnalysisId(analysisId)
        if (rows.isNotEmpty()) videoTagFeedbackDao.insertAll(rows)
        tagPreferenceDao.recomputeAll(now)
    }

    private suspend fun getMultimodalEvidenceSamplesForAuthor(
        secUserId: String,
        tagById: Map<Long, com.blitz.downloader.data.db.TagEntity>,
    ): List<MultimodalEvidenceSample> {
        val acceptedRows = videoTagFeedbackDao.getRecentEvidenceByAuthor(secUserId, "ACCEPTED", limit = 4)
        val rejectedRows = videoTagFeedbackDao.getRecentEvidenceByAuthor(secUserId, "REJECTED", limit = 4)

        val samples = mutableListOf<MultimodalEvidenceSample>()

        for (row in acceptedRows) {
            if (samples.count { it.acceptedTagNames.isNotEmpty() } >= 2) break
            val imagePart = historyImages.loadForSuggestion(row.awemeId, row.evidenceImagePath)
            val tagName = tagById[row.tagId]?.tagName ?: continue
            samples.add(
                MultimodalEvidenceSample(
                    desc = row.desc,
                    sourceId = row.awemeId,
                    acceptedTagNames = listOf(tagName),
                    rejectedTagNames = emptyList(),
                    evidenceImage = imagePart,
                ),
            )
        }

        for (row in rejectedRows) {
            if (samples.count { it.rejectedTagNames.isNotEmpty() } >= 2) break
            val imagePart = historyImages.loadForSuggestion(row.awemeId, row.evidenceImagePath)
            val tagName = tagById[row.tagId]?.tagName ?: continue
            samples.add(
                MultimodalEvidenceSample(
                    desc = row.desc,
                    acceptedTagNames = emptyList(),
                    sourceId = row.awemeId,
                    rejectedTagNames = listOf(tagName),
                    evidenceImage = imagePart,
                ),
            )
        }

        return samples
    }

    private fun groupIntoFewShotExamples(
        rows: List<ConfirmedFeedbackRow>,
        tagNameMap: Map<Long, String>,
    ): List<FewShotExample> = rows.groupBy { it.awemeId }
        .entries
        .take(FEW_SHOT_VIDEO_LIMIT)
        .map { (_, groupRows) ->
            TagSuggestionRequestBuilder.toFewShotExample(
                desc = groupRows.first().desc,
                confirmedTagIds = groupRows.map { it.tagId },
                tagIdToName = tagNameMap,
            )
        }

    private suspend fun videoAllTagNameMap(): Map<Long, String> =
        videoTagRepository.getAvailableTagEntities().associate { it.id to it.tagName }

    companion object {
        private const val TAG = "AiTagSuggestionRepo"

        /** [VisualFeatureProfile] 的 schema 版本，模型升级改变结构时递增。 */
        private const val PROFILE_SCHEMA_VERSION = 1

        /** 偏好摘要采样的目标视频条数。 */
        private const val FEW_SHOT_VIDEO_LIMIT = 5

        /** 累计新增反馈达到这个数量才重新生成一次 PreferenceProfile，design.md 给的区间是 20~50，先取下限。 */
        private const val PREFERENCE_REFRESH_THRESHOLD = 20

        /** 生成 PreferenceProfile 摘要时取的样本行数上限。 */
        private const val PREFERENCE_SUMMARY_ROW_LIMIT = 60
    }
}
