package com.blitz.downloader.viewmodel

import com.blitz.downloader.data.reconcile
import com.blitz.downloader.data.settleAttribution
import com.blitz.downloader.data.pendingAttribution
import com.blitz.downloader.model.AttributionEdit

import android.app.Application
import androidx.room.withTransaction
import com.blitz.downloader.data.AiPreferenceCases
import com.blitz.downloader.data.ThresholdJudgmentChange
import com.blitz.downloader.data.ThresholdChoice
import com.blitz.downloader.data.saveThresholdChoice
import com.blitz.downloader.model.ThresholdBasis
import com.blitz.downloader.model.PreferenceSource
import com.blitz.downloader.model.PreferenceJudgment
import com.blitz.downloader.data.db.BatchAnalysisSessionEntity
import com.blitz.downloader.data.db.BatchAnalysisItemEntity
import com.blitz.downloader.model.BatchReviewLogic
import com.blitz.downloader.model.ThresholdComparison
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.blitz.downloader.data.BatchReviewSelection
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.db.AiTagSuggestionPendingEntity
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.data.db.thresholdScopeIds
import com.blitz.downloader.service.AiBatchAnalysisEvents
import com.blitz.downloader.service.AiBatchAnalysisService
import com.blitz.downloader.service.AiBatchProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.blitz.downloader.llm.TagChangeSuggestion
import com.blitz.downloader.llm.TagChangeSuggestions
import kotlinx.coroutines.NonCancellable
import kotlin.coroutines.EmptyCoroutineContext

data class TagReviewGroup(
    val tagName: String,
    val videos: List<DownloadedVideoEntity>,
    val selectedAwemeIds: Set<String>,
    val isProcessed: Boolean = false,
    val taggedAwemeIds: Set<String> = emptySet(),
    val tagChanges: Map<String, TagChangeSuggestion> = emptyMap(),
)

data class BatchThresholdBelowNote(val tagId: Long?, val reason: String)

data class BatchTagReviewUiState(
    val isLoading: Boolean = true,
    val hasBatches: Boolean = false,
    val fromSelection: Boolean = false,
    val allVideos: List<DownloadedVideoEntity> = emptyList(),
    val sessionVideos: List<DownloadedVideoEntity> = emptyList(),
    val analysisItems: List<BatchAnalysisItemEntity> = emptyList(),
    val nearIds: Set<String> = emptySet(),
    val busyAction: String? = null,
    val latestBatchCount: Int = 0,
    val prevBatchUnlabeledCount: Int = 0,
    val groups: List<TagReviewGroup> = emptyList(),
    val isAnalyzing: Boolean = false,
    val analysisProgress: AiBatchProgress = AiBatchProgress(),
    val excludedAwemeIds: Set<String> = emptySet(),
    val isReviewCompleted: Boolean = false,
    val conflictingVideoIds: Set<String> = emptySet(),
    val allTags: List<String> = emptyList(),
    val parentMap: Map<String, String> = emptyMap(),
    val tagCategories: Map<String, String> = emptyMap(),
    val videoExistingTags: Map<String, Set<String>> = emptyMap(),
    val videoSuggestedTags: Map<String, Set<String>> = emptyMap(),
    val videoTagChanges: Map<String, List<TagChangeSuggestion>> = emptyMap(),
    val thresholdTagIds: Map<String, Long> = emptyMap(),
    val thresholdBelowNotes: Map<String, BatchThresholdBelowNote> = emptyMap(),
    val thresholdAttributions: Map<String, Long> = emptyMap(),
    val logs: List<com.blitz.downloader.llm.AiAnalysisLogEntry> = emptyList(),
    val isLogSheetVisible: Boolean = false,
) {
    val canValidateTags: Boolean
        get() = isReviewCompleted && sessionVideos.isNotEmpty() && !isLoading && !isAnalyzing && busyAction == null
}

sealed interface BatchTagReviewEvent {
    data class ValidationCompleted(val conflictCount: Int) : BatchTagReviewEvent
    data object ValidationOutdated : BatchTagReviewEvent
    data object ShowAiDisabledHint : BatchTagReviewEvent
    data class ShowToast(val message: String) : BatchTagReviewEvent
    data class ActionDone(val action: String, val count: Int = 0) : BatchTagReviewEvent
    data class ActionFailed(val reason: String) : BatchTagReviewEvent
}

class BatchTagReviewViewModel(app: Application, private val savedState: SavedStateHandle) : AndroidViewModel(app) {

    private val db = (getApplication<Application>() as BlitzApp).database
    private val preferenceCases = AiPreferenceCases(db)
    private val batchDao = db.downloadBatchDao()
    private val sessionDao = db.batchAnalysisDao()
    private val selectionKey = savedState.get<String>(BatchReviewSelection.EXTRA)
    private var selectedIds: List<String>? = null
    private val stateMutex = Mutex()
    private var leaving = false
    private var savingEdit = false

    // 页面重建、进入后台或打开播放器不会清除 ViewModel。真正离开时等最后一次
    // 写入结束，再由应用作用域检查自动备份开关和暂停状态。
    override fun onCleared() {
        leaving = true
        backupTagsOnExit()
        super.onCleared()
    }

    private fun backupTagsOnExit() {
        if (leaving && !savingEdit && savedState.remove<Boolean>("pendingTagBackup") == true) {
            getApplication<BlitzApp>().onUserTagsChanged()
        }
    }

    private val gson = Gson()
    private var loadedLatestBatchId: Long? = null
    private var loadedSourceBatchIds: String = ""
    private var currentSession: BatchAnalysisSessionEntity? = null
    private val knownSuccessfulIds = mutableSetOf<String>()
    private val thresholdBelowNotes = mutableMapOf<String, BatchThresholdBelowNote>()
    private val groupThresholdJudgments = mutableMapOf<String, ThresholdJudgmentChange>()
    private val manualThresholdJudgments = mutableMapOf<String, ThresholdJudgmentChange>()

    private data class ReviewState(
        val processed: Set<String> = emptySet(),
        val applied: Map<String, Map<String, Set<String>>> = emptyMap(),
        val automatic: Set<String> = emptySet(),
        val undone: Set<String> = emptySet(),
        val selections: Map<String, Set<String>> = emptyMap(),
        val knownIds: Set<String> = emptySet(),
        val removed: Map<String, Map<String, Set<String>>>? = null,
        val belowNotes: Map<String, BatchThresholdBelowNote>? = null,
        val groupThreshold: Map<String, ThresholdJudgmentChange>? = null,
        val manualThreshold: Map<String, ThresholdJudgmentChange>? = null,
    )

    private fun reviewState() = ReviewState(processedGroupNames.toSet(), appliedCascadedTagsByGroup.toMap(),
        autoProcessedGroupNames.toSet(), manuallyUndoneGroupNames.toSet(), groupSelections.mapValues { it.value.toSet() },
        knownSuccessfulIds.toSet(), removedTagsByGroup.toMap(), thresholdBelowNotes.toMap(),
        groupThresholdJudgments.toMap(), manualThresholdJudgments.toMap())

    private fun restoreReview(state: ReviewState) {
        knownSuccessfulIds.clear()
        knownSuccessfulIds.addAll(state.knownIds)
        processedGroupNames.clear()
        processedGroupNames.addAll(state.processed)
        appliedCascadedTagsByGroup.clear()
        appliedCascadedTagsByGroup.putAll(state.applied)
        removedTagsByGroup.clear()
        removedTagsByGroup.putAll(state.removed.orEmpty())
        autoProcessedGroupNames.clear()
        autoProcessedGroupNames.addAll(state.automatic)
        manuallyUndoneGroupNames.clear()
        manuallyUndoneGroupNames.addAll(state.undone)
        groupSelections.clear()
        state.selections.forEach { (tag, ids) -> groupSelections[tag] = ids.toMutableSet() }
        thresholdBelowNotes.clear()
        thresholdBelowNotes.putAll(state.belowNotes.orEmpty())
        groupThresholdJudgments.clear()
        groupThresholdJudgments.putAll(state.groupThreshold.orEmpty())
        manualThresholdJudgments.clear()
        manualThresholdJudgments.putAll(state.manualThreshold.orEmpty())
    }

    private suspend fun persistReview() {
        val session = currentSession ?: return
        val json = gson.toJson(reviewState())
        if (session.reviewJson != json) {
            sessionDao.saveReview(session.id, json)
            currentSession = session.copy(reviewJson = json)
        }
    }

    private val videoRepo = (getApplication<Application>() as BlitzApp).downloadedVideoRepository
    private val tagRepo = (getApplication<Application>() as BlitzApp).videoTagRepository
    private val aiRepo = (getApplication<Application>() as BlitzApp).aiTagSuggestionRepository
    private val pendingDao = db.aiTagSuggestionPendingDao()
    private val videoTagDao = db.videoTagDao()
    private val downloadedVideoDao = db.downloadedVideoDao()
    private val feedbackDao = db.videoTagFeedbackDao()

    private val _uiState = MutableStateFlow(BatchTagReviewUiState())
    val uiState: StateFlow<BatchTagReviewUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<BatchTagReviewEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<BatchTagReviewEvent> = _events.asSharedFlow()

    /** 内存态：已被用户「确认」或「跳过」的分组标签名集合 */
    private val processedGroupNames = mutableSetOf<String>()

    /** 内存态：已被用户「确认」的分组标签名及其成功写入的各标签（含级联父标签）与 awemeId 集合映射，供撤销时精准回滚 */
    private val appliedCascadedTagsByGroup = mutableMapOf<String, Map<String, Set<String>>>()
    private val removedTagsByGroup = mutableMapOf<String, Map<String, Set<String>>>()

    /** 内存态：自动标记为已处理的分组标签名集合（源自收藏夹等已有同名标签） */
    private val autoProcessedGroupNames = mutableSetOf<String>()

    /** 内存态：已被用户手动长按撤销的分组标签名集合，防止在 reload 时再次被自动标记为已处理 */
    private val manuallyUndoneGroupNames = mutableSetOf<String>()

    /** 内存态：组内勾选状态，tagName -> 选中的 awemeId 集合 */
    private val groupSelections = mutableMapOf<String, MutableSet<String>>()

    /** 内存态：当前会话内已接收到的建议行，避免在确认写反馈后由 DB 删除导致已确认分组直接消失 */
    private val sessionPendingRows = mutableMapOf<String, AiTagSuggestionPendingEntity>()

    init {
        loadData()
        observeAnalysisEvents()
    }

    private fun observeAnalysisEvents() {
        viewModelScope.launch {
            AiBatchAnalysisEvents.isAnalyzing.collect { analyzing ->
                _uiState.value = _uiState.value.copy(isAnalyzing = analyzing)
            }
        }
        viewModelScope.launch {
            AiBatchAnalysisEvents.progress.collect { progress ->
                _uiState.value = _uiState.value.copy(analysisProgress = progress)
            }
        }
        viewModelScope.launch {
            combine(
                sessionDao.observeSession(), sessionDao.observeItems(), batchDao.observeRecentBatches(),
                db.tagDao().observeCategoryOnlyNames().distinctUntilChanged(),
            ) { _, _, _, _ -> Unit }
                .collect { reloadPendingGroups() }
        }
        viewModelScope.launch {
            com.blitz.downloader.llm.AiAnalysisLogStore.logs.collect { logList ->
                _uiState.value = _uiState.value.copy(logs = logList)
            }
        }
    }

    fun loadData() {
        viewModelScope.launch {
            stateMutex.withLock {
                _uiState.value = _uiState.value.copy(isLoading = true)
                try {
                    reloadLocked()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    _events.emit(BatchTagReviewEvent.ActionFailed(e.message.orEmpty()))
                } finally {
                    _uiState.value = _uiState.value.copy(isLoading = false)
                }
            }
        }
    }

    /**
     * 切换视频是否参与 LLM 分析的排除状态
     */
    fun toggleVideoExclusion(awemeId: String) {
        if (_uiState.value.isAnalyzing || _uiState.value.busyAction != null) {
            _events.tryEmit(BatchTagReviewEvent.ShowToast("LLM 分析进行中，暂时无法修改待分析项"))
            return
        }
        val current = _uiState.value.excludedAwemeIds
        val updated = if (current.contains(awemeId)) {
            current - awemeId
        } else {
            current + awemeId
        }
        _uiState.value = _uiState.value.copy(excludedAwemeIds = updated)
        reloadPendingGroups()
    }

    /**
     * 恢复所有已排除的视频，重新全部参与 LLM 分析
     */
    fun restoreAllExcludedVideos() {
        if (_uiState.value.isAnalyzing || _uiState.value.busyAction != null) {
            _events.tryEmit(BatchTagReviewEvent.ShowToast("LLM 分析进行中，暂时无法修改待分析项"))
            return
        }
        _uiState.value = _uiState.value.copy(excludedAwemeIds = emptySet())
        reloadPendingGroups()
    }

    /**
     * 标记视频为已观看（写库并更新内存状态）
     */
    fun markVideoWatched(awemeId: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                videoRepo.markWatched(listOf(awemeId))
            }
            val updated = _uiState.value.allVideos.map {
                if (it.awemeId == awemeId) it.copy(watched = true) else it
            }
            _uiState.value = _uiState.value.copy(allVideos = updated)
            reloadPendingGroups()
        }
    }

    private fun reloadPendingGroups() {
        viewModelScope.launch {
            stateMutex.withLock {
                try { reloadLocked() } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    _events.emit(BatchTagReviewEvent.ActionFailed(e.message.orEmpty()))
                }
            }
        }
    }

    /** All state mutations and DB refreshes are serialized, including service updates. */
    private suspend fun reloadLocked() {
        val batches = if (selectionKey == null) batchDao.getRecentBatches(2) else emptyList()
        val latestBatchId = batches.firstOrNull()?.id
        loadedSourceBatchIds = selectionKey ?: batches.joinToString("|") { it.id.toString() }
        if (latestBatchId != loadedLatestBatchId) {
            loadedLatestBatchId = latestBatchId
            _uiState.value = _uiState.value.copy(excludedAwemeIds = emptySet(), conflictingVideoIds = emptySet())
        }
        val batchVideos = withContext(Dispatchers.IO) {
            batches.map { batch ->
                val ids = batch.awemeIds.split('|').filter { it.isNotBlank() }.distinct()
                val found = videoRepo.getByAwemeIds(ids).associateBy { it.awemeId }
                ids.mapNotNull(found::get)
            }
        }
        val latest = batchVideos.getOrElse(0) { emptyList() }
        val storedSession = withContext(Dispatchers.IO) { sessionDao.latestSession() }
        var session = storedSession?.takeIf {
            matchesSource(it, latestBatchId)
        }
        if (selectionKey == null && storedSession == null) {
            // Upgrade compatibility: only known successful pending rows, never fabricated failures.
            val videos = batchVideos.flatten().distinctBy { it.awemeId }.filter { it.mediaType == "video" }
            val rows = withContext(Dispatchers.IO) { videos.map { it.awemeId }.chunked(500).flatMap { pendingDao.getByAwemeIds(it) } }
            if (rows.isNotEmpty()) {
                val legacy = BatchAnalysisSessionEntity(java.util.UUID.randomUUID().toString(),
                    System.currentTimeMillis(), batches.joinToString("|") { it.id.toString() }, finished = true, isLegacy = true)
                val videoMap = videos.associateBy { it.awemeId }
                db.withTransaction {
                    sessionDao.saveSession(legacy)
                    sessionDao.saveItems(rows.mapIndexed { index, row ->
                        BatchAnalysisItemEntity(legacy.id, row.awemeId, index, gson.toJson(videoMap.getValue(row.awemeId)),
                            BatchAnalysisItemEntity.SUCCEEDED, analysisId = row.analysisId, suggestedTags = row.suggestedTags)
                    })
                }
                session = legacy
            }
        }
        if (session != null && !session.finished && !AiBatchAnalysisService.isSessionActive(session.id)) {
            val interrupted = session
            db.withTransaction {
                sessionDao.failUnfinished(interrupted.id, "分析已中断，请重新分析或人工打标签")
                sessionDao.finish(interrupted.id)
            }
            session = interrupted.copy(finished = true)
        }
        if (session?.id != currentSession?.id) {
            _uiState.value = _uiState.value.copy(conflictingVideoIds = emptySet())
            restoreReview(session?.let { gson.fromJson(it.reviewJson, ReviewState::class.java) } ?: ReviewState())
        }
        currentSession = session
        val categoryOnly = withContext(Dispatchers.IO) { tagRepo.getCategoryOnlyTags() }
        val review = reviewState()
        val filteredReview = review.copy(
            processed = review.processed - categoryOnly,
            applied = (review.applied - categoryOnly).mapValues { (_, tags) -> tags - categoryOnly },
            automatic = review.automatic - categoryOnly,
            undone = review.undone - categoryOnly,
            selections = review.selections - categoryOnly,
            removed = (review.removed.orEmpty() - categoryOnly).mapValues { (_, tags) -> tags - categoryOnly },
        )
        if (review != filteredReview) {
            restoreReview(filteredReview)
            persistReview()
        }
        val items = withContext(Dispatchers.IO) { session?.let { sessionDao.items(it.id) }.orEmpty() }
        val candidates = if (selectionKey == null) {
            BatchReviewLogic.mergeBatchVideos(latest, batchVideos.getOrElse(1) { emptyList() })
        } else withContext(Dispatchers.IO) {
            val ids = selectedIds ?: (BatchReviewSelection.read(getApplication(), selectionKey)
                ?: items.map { it.awemeId }).also { selectedIds = it }
            val byId = videoRepo.getByAwemeIds(ids).associateBy { it.awemeId }
            ids.mapNotNull(byId::get).filter { it.mediaType == "video" }
        }
        val currentVideos = withContext(Dispatchers.IO) { videoRepo.getByAwemeIds(items.map { it.awemeId }).associateBy { it.awemeId } }
        val sessionVideos = items.map { currentVideos[it.awemeId] ?: gson.fromJson(it.videoJson, DownloadedVideoEntity::class.java) }
        sessionPendingRows.clear()
        items.filter { it.status == BatchAnalysisItemEntity.SUCCEEDED && it.analysisId != null }.forEach {
            sessionPendingRows[it.awemeId] = AiTagSuggestionPendingEntity(it.awemeId, it.analysisId!!,
                BatchReviewLogic.reviewableTags(it.reviewTags ?: it.suggestedTags, categoryOnly).joinToString("|"),
                session?.createdAtMillis ?: 0L)
        }
        db.attributionDao().prune()
        val allTags = withContext(Dispatchers.IO) { tagRepo.getAssignableTags() }
        val thresholdTagIds = withContext(Dispatchers.IO) {
            tagRepo.getAvailableTagEntities().filter { it.id > 0 && !it.categoryOnly && it.tagName != ThresholdComparison.MODIFIER }
                .associate { it.tagName to it.id }
        }
        val changesByAnalysis = withContext(Dispatchers.IO) {
            aiRepo.tagChangesForAnalyses(items.mapNotNull { it.analysisId })
        }
        val nearIds = items.mapNotNull { it.analysisId }.chunked(400).flatMap {
            db.thresholdVideoDao().reviewVideos(it)
        }.toSet()
        val videoChanges = items.associate { it.awemeId to changesByAnalysis[it.analysisId].orEmpty() }
        val tagCategories = withContext(Dispatchers.IO) { tagRepo.getParentMap() }
        val parentMap = tagCategories.filterValues { it !in categoryOnly }
        val existing = withContext(Dispatchers.IO) {
            tagsForVideos(sessionVideos.map { it.awemeId })
                .groupBy({ it.awemeId }, { it.tagName }).mapValues { it.value.toSet() }
        }
        // Results can arrive while an earlier group is already confirmed/skipped.
        val incoming = items.filter { it.status == BatchAnalysisItemEntity.SUCCEEDED && it.awemeId !in knownSuccessfulIds }
        if (incoming.isNotEmpty()) {
            for (item in incoming) {
                for (tag in BatchReviewLogic.reviewableTags(item.suggestedTags, categoryOnly)) {
                    processedGroupNames.remove(tag)
                    autoProcessedGroupNames.remove(tag)
                    if (tag != ThresholdComparison.MODIFIER || item.awemeId !in nearIds) groupSelections[tag]?.add(item.awemeId)
                }
                knownSuccessfulIds.add(item.awemeId)
            }
            persistReview()
        }
        val autoTags = BatchReviewLogic.findAutoProcessableTags(sessionPendingRows.values.toList(),
            sessionVideos, existing, manuallyUndoneGroupNames) -
            videoChanges.values.flatten().filter { it.action == "replace" }.map { it.tagName }.toSet()
        val newlyAuto = autoTags - processedGroupNames
        if (newlyAuto.isNotEmpty()) {
            val before = reviewState()
            try {
                db.withTransaction {
                    processedGroupNames.addAll(newlyAuto)
                    autoProcessedGroupNames.addAll(newlyAuto)
                    for ((id, row) in sessionPendingRows) {
                        val auto = row.suggestedTags.split('|').filter { it in newlyAuto && it in existing[id].orEmpty() }
                        auto.forEach { recordGroupSource(id, it, PreferenceSource.AUTO_EXISTING) }
                    }
                    checkAndRecordFeedbacks()
                    persistReview()
                }
            } catch (e: Exception) { restoreReview(before); throw e }
        }
        val groupExisting = existing.mapValues { (id, names) ->
            names - videoChanges[id].orEmpty()
                .filter { it.action == "replace" && it.tagName !in processedGroupNames }.map { it.tagName }.toSet()
        }
        val allGroups = BatchReviewLogic.buildTagGroups(sessionPendingRows.values.toList(), sessionVideos,
            processedGroupNames, groupSelections, groupExisting, manuallyUndoneGroupNames, parentMap.values.toSet())
        val groups = allGroups.map { group ->
            group.copy(
                selectedAwemeIds = if (group.tagName==ThresholdComparison.MODIFIER && group.tagName !in groupSelections)
                    group.selectedAwemeIds - nearIds else group.selectedAwemeIds,
                tagChanges = group.videos.mapNotNull { video ->
                    videoChanges[video.awemeId]?.firstOrNull { it.tagName == group.tagName }?.let { video.awemeId to it }
                }.toMap(),
            )
        }
        _uiState.value = _uiState.value.copy(
            fromSelection = selectionKey != null, hasBatches = batches.isNotEmpty(), allVideos = candidates, sessionVideos = sessionVideos,
            analysisItems = items, nearIds = nearIds, groups = groups, allTags = allTags, parentMap = parentMap, tagCategories = tagCategories,
            latestBatchCount = latest.count(BatchReviewLogic::isEligibleForAnalysis),
            prevBatchUnlabeledCount = if (selectionKey != null) 0 else candidates.size - latest.count(BatchReviewLogic::isEligibleForAnalysis),
            excludedAwemeIds = _uiState.value.excludedAwemeIds.intersect(candidates.map { it.awemeId }.toSet()),
            videoExistingTags = existing,
            videoSuggestedTags = items.associate { it.awemeId to BatchReviewLogic.reviewableTags(it.suggestedTags, categoryOnly).toSet() },
            videoTagChanges = videoChanges,
            thresholdTagIds = thresholdTagIds,
            thresholdBelowNotes = thresholdBelowNotes.toMap(),
            thresholdAttributions = (groupThresholdJudgments + manualThresholdJudgments)
                .filterValues { it.saved.positive }.mapValues { it.value.saved.tagId },
            isReviewCompleted = session?.isLegacy != true && BatchReviewLogic.isSessionReviewCompleted(items, session?.finished == true, allGroups),
        )
    }

    private fun matchesSource(session: BatchAnalysisSessionEntity, latestBatchId: Long?): Boolean =
        if (selectionKey != null) session.sourceBatchIds == selectionKey
        else BatchReviewLogic.matchesLatestBatch(session.sourceBatchIds, latestBatchId)

    private suspend fun tagsForVideos(ids: Collection<String>) =
        ids.chunked(500).flatMap { videoTagDao.getTagsForVideos(it) }

    /** 手动入口保留；校验与标签保存共用锁，防止交错读取。 */
    fun validateTags() {
        if (!_uiState.value.canValidateTags) return
        val expectedSession = currentSession ?: return
        _uiState.value = _uiState.value.copy(busyAction = "validate")
        viewModelScope.launch {
            stateMutex.withLock {
                try {
                    validateTagsLocked(expectedSession)
                } finally {
                    _uiState.value = _uiState.value.copy(busyAction = null)
                }
            }
        }
    }

    /** 调用方持有 stateMutex；失败只提示，不回滚之前已提交的人工编辑。 */
    private suspend fun validateTagsLocked(expectedSession: BatchAnalysisSessionEntity) {
        try {
            val conflictCount = db.withTransaction {
                val session = sessionDao.latestSession()
                val latestBatchId = batchDao.getRecentBatches(1).firstOrNull()?.id
                val items = sessionDao.items(expectedSession.id)
                // 排队期间可能有新下载、迟到的分析结果或其他页面改动审核状态。
                if (session == null || session != expectedSession || !session.finished || session.isLegacy ||
                    !matchesSource(session, latestBatchId) ||
                    items != _uiState.value.analysisItems || items.isEmpty() || items.any { !it.isTerminal }
                ) return@withTransaction null

                val tags = tagRepo.getAvailableTagEntities()
                val actualTags = tagsForVideos(items.map { it.awemeId }.distinct())
                    .groupBy({ it.awemeId }, { it.tagName }).mapValues { it.value.toSet() }
                val allowed = _uiState.value.videoTagChanges.mapValues { (_, changes) ->
                    changes.filter { it.action == "coexist" && it.reason.isNotBlank() }
                        .map { it.relatedTags + it.tagName }
                }
                val conflicts = BatchReviewLogic.findConflictingVideos(tags, actualTags, allowed)
                val categories = tags.filter { it.categoryOnly }.map { it.tagName }.toSet()
                val tagCategories = tags.filter { it.parentTagName.isNotBlank() }
                    .associate { it.tagName to it.parentTagName }
                // 事务内发布，避免读取完成到结果生效之间夹入标签或规则写入。
                withContext(Dispatchers.Main.immediate) {
                    _uiState.value = _uiState.value.copy(
                        conflictingVideoIds = conflicts,
                        videoExistingTags = actualTags,
                        allTags = tags.filterNot { it.categoryOnly }.map { it.tagName },
                        parentMap = tagCategories.filterValues { it !in categories },
                        tagCategories = tagCategories,
                    )
                }
                conflicts.size
            }
            if (conflictCount == null) {
                reloadLocked()
                _events.emit(BatchTagReviewEvent.ValidationOutdated)
            } else {
                _events.emit(BatchTagReviewEvent.ValidationCompleted(conflictCount))
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            _events.emit(BatchTagReviewEvent.ActionFailed(e.message.orEmpty()))
        }
    }

    /** Prevent duplicate clicks before launching; roll back memory together with the DB transaction. */
    private fun edit(
        action: String, count: () -> Int = { 0 }, finishIfClosed: Boolean = false, block: suspend () -> Unit,
    ) {
        if (_uiState.value.busyAction != null) return
        _uiState.value = _uiState.value.copy(busyAction = action)
        viewModelScope.launch {
            // 标签保存可能还在等待列表刷新释放锁。退出时要保留这次已接受的写入，
            // 但后续界面刷新仍随页面关闭取消。
            val writeContext = if (finishIfClosed) NonCancellable else EmptyCoroutineContext
            savingEdit = finishIfClosed
            withContext(writeContext) { stateMutex.lock() }
            try {
                val before = reviewState()
                val oldRows = sessionPendingRows.toMap()
                val oldSession = currentSession
                var committed = false
                try {
                    withContext(writeContext) {
                        tagRepo.withTagEdits(onTagsCommitted = { savedState["pendingTagBackup"] = true }) {
                            check(currentSession == null || sessionDao.latestSession()?.id == currentSession?.id) {
                                "分析会话已更新，请重新打开"
                            }
                            block()
                            persistReview()
                        }
                    }
                    committed = true
                    if (leaving) return@launch
                    // Once committed, a refresh failure must not roll back the in-memory decision.
                    val refreshed = try {
                        reloadLocked()
                        true
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        _events.emit(BatchTagReviewEvent.ActionFailed(e.message.orEmpty()))
                        false
                    }
                    _events.emit(BatchTagReviewEvent.ActionDone(action, count()))

                    // 保存与校验在同一把锁内串行，但校验不属于写入事务。
                    // 只忽略本次编辑占用的 busy，其他完成条件与手动入口一致。
                    if (refreshed && action in setOf("confirm", "skip", "save", "delete") &&
                        _uiState.value.copy(busyAction = null).canValidateTags
                    ) {
                        currentSession?.let { session ->
                            _uiState.value = _uiState.value.copy(busyAction = "validate")
                            validateTagsLocked(session)
                        }
                    }
                } catch (e: Exception) {
                    if (!committed) {
                        restoreReview(before)
                        currentSession = oldSession
                        sessionPendingRows.clear(); sessionPendingRows.putAll(oldRows)
                    }
                    if (e is CancellationException) throw e
                    _events.emit(BatchTagReviewEvent.ActionFailed(e.message.orEmpty()))
                }
            } finally {
                stateMutex.unlock()
                savingEdit = false
                backupTagsOnExit()
                _uiState.value = _uiState.value.copy(busyAction = null)
            }
        }
    }

    /** 组内取消/恢复单条视频勾选 */
    fun toggleVideoSelection(tagName: String, awemeId: String) {
        if (_uiState.value.busyAction != null) return
        val group = _uiState.value.groups.find { it.tagName == tagName && !it.isProcessed } ?: return
        val currentSelected = groupSelections[tagName] ?: group.selectedAwemeIds
        val updatedSelected = com.blitz.downloader.model.BatchReviewLogic.toggleSelection(currentSelected, awemeId)
        edit("selection", { updatedSelected.size }) {
            if (tagName == ThresholdComparison.MODIFIER && awemeId in updatedSelected) thresholdBelowNotes.remove(awemeId)
            groupSelections[tagName] = updatedSelected.toMutableSet()
            val updatedGroups = _uiState.value.groups.map { g ->
                if (g.tagName == tagName) {
                    g.copy(selectedAwemeIds = updatedSelected)
                } else {
                    g
                }
            }
            _uiState.value = _uiState.value.copy(groups = updatedGroups)
        }
    }

    /** 组内反选视频 */
    fun invertGroupSelection(tagName: String) {
        if (_uiState.value.busyAction != null) return
        val group = _uiState.value.groups.find { it.tagName == tagName && !it.isProcessed } ?: return
        val allIds = group.videos.map { it.awemeId }.toSet()
        val currentSelected = groupSelections[tagName] ?: group.selectedAwemeIds
        val updatedSelected = com.blitz.downloader.model.BatchReviewLogic.invertSelection(allIds, currentSelected)
        edit("selection", { updatedSelected.size }) {
            if (tagName == ThresholdComparison.MODIFIER) thresholdBelowNotes.keys.removeAll(updatedSelected)
            groupSelections[tagName] = updatedSelected.toMutableSet()
            val updatedGroups = _uiState.value.groups.map { g ->
                if (g.tagName == tagName) {
                    g.copy(selectedAwemeIds = updatedSelected)
                } else {
                    g
                }
            }
            _uiState.value = _uiState.value.copy(groups = updatedGroups)
        }
    }

    fun saveThresholdBelowNote(awemeId: String, note: BatchThresholdBelowNote?) {
        val modifier = ThresholdComparison.MODIFIER
        edit("threshold_reason") {
            val state = _uiState.value
            val group = state.groups.firstOrNull { it.tagName == modifier && !it.isProcessed }
            check(group != null && group.videos.any { it.awemeId == awemeId } && awemeId !in group.selectedAwemeIds &&
                modifier in state.videoSuggestedTags[awemeId].orEmpty()) { "请先取消勾选该视频的夯建议" }
            if (note == null) thresholdBelowNotes.remove(awemeId)
            else thresholdBelowNotes[awemeId] = validateThresholdBelowNote(awemeId, note, state.videoExistingTags[awemeId].orEmpty())
        }
    }

    private fun suggestedThresholdTagId(awemeId: String): Long? {
        val state = _uiState.value
        val tag = state.videoTagChanges[awemeId].orEmpty().firstNotNullOfOrNull { it.thresholdTag }
        return state.thresholdTagIds[tag]
    }

    private fun validateThresholdBelowNote(awemeId: String, note: BatchThresholdBelowNote, tags: Collection<String>): BatchThresholdBelowNote {
        val reason = ThresholdBasis.normalize(note.reason).ifBlank { ThresholdBasis.OVERALL_VALUE }
        require(ThresholdBasis.withinLimit(reason)) { "略低原因过长" }
        val id = note.tagId?.takeIf { candidate ->
            candidate == suggestedThresholdTagId(awemeId) || tags.any { _uiState.value.thresholdTagIds[it] == candidate }
        }
        require(id!=null || ThresholdBasis.text(reason).isNotBlank()) { "请选择略低归因" }
        return BatchThresholdBelowNote(id, reason)
    }

    /** 确认某组：写入组内当前选中的视频标签（含级联父标签），并从取消勾选的视频中剔除该标签（纠偏） */
    fun confirmGroup(tagName: String) {
        val group = _uiState.value.groups.find { it.tagName == tagName && !it.isProcessed } ?: return
        var writtenCount = 0
        edit("confirm", { writtenCount }, finishIfClosed = true) {
            group.videos.forEach { video -> sessionPendingRows[video.awemeId]?.let { db.thresholdVideoDao().stop(it.analysisId) } }
            val reviewingModifier = tagName == ThresholdComparison.MODIFIER
            val selectedIds = group.selectedAwemeIds
            val unselectedIds = group.videos.map { it.awemeId }.toSet() - selectedIds

            withContext(Dispatchers.IO) {
                val categoryOnly = tagRepo.getCategoryOnlyTags()
                if (tagName in categoryOnly) return@withContext
                val parentMap = tagRepo.getParentMap()
                val ancestors = com.blitz.downloader.model.TagHierarchy.ancestorsOf(tagName, parentMap)
                val allTagsToAdd = listOf(tagName) + ancestors.filterNot(categoryOnly::contains)

                if (selectedIds.isNotEmpty()) {
                    // 查询打标前已有标签，记录本次确认真正新追加的标签（含级联父标签），供撤销时精准回滚
                    val beforeTags = tagsForVideos(selectedIds.toList())
                        .groupBy({ it.awemeId }, { it.tagName })
                        .mapValues { it.value.toSet() }

                    val actuallyAdded = mutableMapOf<String, Set<String>>()
                    for (tag in allTagsToAdd) {
                        val lackingIds = selectedIds.filter { id -> tag !in (beforeTags[id] ?: emptySet()) }.toSet()
                        if (lackingIds.isNotEmpty()) {
                            actuallyAdded[tag] = lackingIds
                        }
                    }

                    val removed = mutableMapOf<String, MutableSet<String>>()
                    val currentEntities = tagRepo.getAvailableTagEntities().associateBy { it.tagName }
                    for (id in selectedIds) {
                        val current = beforeTags[id].orEmpty()
                        val change = group.tagChanges[id]
                        if (change?.action == "replace") {
                            val target = currentEntities[tagName]
                            check(target != null && currentEntities[target.parentTagName]?.isExclusive == true &&
                                change.replacedTags.all { currentEntities[it]?.parentTagName == target.parentTagName }) {
                                "标签分类已变化，请重新分析后确认替换"
                            }
                            for (old in change.replacedTags.intersect(current)) {
                                removed.getOrPut(old) { mutableSetOf() }.add(id)
                            }
                        }
                        val next = TagChangeSuggestions.apply(current, allTagsToAdd.toSet(), listOfNotNull(change))
                        val source = when (change?.action) {
                            "replace" -> PreferenceSource.HUMAN_REPLACE
                            "coexist" -> PreferenceSource.HUMAN_COEXIST
                            else -> PreferenceSource.HUMAN_CONFIRM
                        }
                        val decisions = buildMap {
                            put(tagName, PreferenceJudgment.POSITIVE to source)
                            change?.replacedTags.orEmpty().filter { it in current && it !in next }.forEach {
                                put(it, PreferenceJudgment.NEGATIVE to source)
                            }
                            change?.takeIf { it.action == "coexist" }?.relatedTags.orEmpty().filter { it in next }.forEach {
                                put(it, PreferenceJudgment.POSITIVE to source)
                            }
                        }
                        if (tagRepo.setTagsAsUserEdit(id, next, decisions, sessionPendingRows[id]?.analysisId,
                                captureDiff = false, includeModifierFeedback = false)
                        ) writtenCount++
                        if (reviewingModifier) {
                            sessionPendingRows[id]?.let { pending ->
                                db.pendingAttribution(id,pending.analysisId,suggestedThresholdTagId(id))
                            }
                            thresholdBelowNotes.remove(id)
                            manualThresholdJudgments[id]?.takeUnless { it.saved.positive }?.let {
                                tagRepo.restoreBatchThresholdJudgment(it)
                                manualThresholdJudgments.remove(id)
                            }
                            // 默认勾选仅接收 AI 归因。明确的单属性判断由逐条编辑写入。
                        }
                    }
                    val previousRemoved = removedTagsByGroup[tagName].orEmpty()
                    removedTagsByGroup[tagName] = (previousRemoved.keys + removed.keys).associateWith { old ->
                        previousRemoved[old].orEmpty() + removed[old].orEmpty()
                    }
                    val previous = appliedCascadedTagsByGroup[tagName].orEmpty()
                    appliedCascadedTagsByGroup[tagName] = (previous.keys + actuallyAdded.keys).associateWith { tag ->
                        previous[tag].orEmpty() + actuallyAdded[tag].orEmpty()
                    }
                }

                // 若用户在撤销后取消了某些视频的勾选（纠偏排除误打标签的视频），将该标签从这些视频中删除
                if (unselectedIds.isNotEmpty()) {
                    tagRepo.removeTagFromVideos(unselectedIds, tagName)
                    unselectedIds.forEach {
                        db.reconcile(it)
                        if (reviewingModifier) sessionPendingRows[it]?.let { row -> db.attributionDao().discard(row.analysisId) }
                        recordGroupSource(it, tagName, PreferenceSource.HUMAN_REMOVE)
                    }
                    if (reviewingModifier) {
                        unselectedIds.forEach { id ->
                            val note = thresholdBelowNotes[id] ?: return@forEach
                            val tagId = note.tagId ?: return@forEach
                            tagRepo.recordBatchThresholdJudgment(id, tagId, positive = false,
                                reason = note.reason, pendingTagId = suggestedThresholdTagId(id))
                                ?.let { groupThresholdJudgments[id] = it }
                        }
                    }
                }
                if (reviewingModifier) group.videos.forEach { video ->
                    val key = video.awemeId
                    sessionPendingRows[key]?.analysisId?.let { id ->
                        val tag = manualThresholdJudgments[key]?.saved?.takeIf { it.positive }?.tagId
                        val below = (groupThresholdJudgments[key] ?: manualThresholdJudgments[key])?.saved?.takeUnless { it.positive }
                        val choice = if (key in selectedIds) ThresholdChoice(tag,accepted=true)
                            else ThresholdChoice(below=listOfNotNull(below?.tagId),declined=below!=null || key !in _uiState.value.nearIds)
                        db.saveThresholdChoice(id,choice)
                    }
                }
                processedGroupNames.add(tagName)
                manuallyUndoneGroupNames.remove(tagName)
                checkAndRecordFeedbacks()
            }

        }
    }

    /** 跳过某组：不写入标签；若为自动标记的已有标签组，跳过则表示纠偏清除该标签 */
    fun skipGroup(tagName: String) {
        if (_uiState.value.groups.none { it.tagName == tagName && !it.isProcessed }) return
        edit("skip", finishIfClosed = true) {
            val group = _uiState.value.groups.find { it.tagName == tagName }
            val groupVideoIds = group?.videos?.map { it.awemeId } ?: emptyList()

            withContext(Dispatchers.IO) {
                if (tagName in tagRepo.getCategoryOnlyTags()) return@withContext
                if (tagName in autoProcessedGroupNames && groupVideoIds.isNotEmpty()) {
                    tagRepo.removeTagFromVideos(groupVideoIds, tagName)
                }
                groupVideoIds.forEach { id ->
                    sessionPendingRows[id]?.let { db.thresholdVideoDao().stop(it.analysisId) }
                    db.reconcile(id)
                    if (tagName==ThresholdComparison.MODIFIER) sessionPendingRows[id]?.let { db.saveThresholdChoice(it.analysisId,ThresholdChoice()) }
                    recordGroupSource(id, tagName, PreferenceSource.SKIPPED)
                }
                appliedCascadedTagsByGroup[tagName] = emptyMap()
                removedTagsByGroup[tagName] = emptyMap()
                processedGroupNames.add(tagName)
                manuallyUndoneGroupNames.remove(tagName)
                checkAndRecordFeedbacks()
            }

        }
    }

    /** 撤销已处理（确认或跳过）的标签分组 */
    fun undoGroup(tagName: String) {
        val group = _uiState.value.groups.find { it.tagName == tagName && it.isProcessed } ?: return
        edit("undo", finishIfClosed = true) {
            val cascadedAdded = appliedCascadedTagsByGroup.remove(tagName) ?: emptyMap()
            val removed = removedTagsByGroup.remove(tagName).orEmpty()
            val groupVideoIds = group.videos.map { it.awemeId }.toSet()
            groupVideoIds.forEach { id -> sessionPendingRows[id]?.let { db.thresholdVideoDao().stop(it.analysisId) } }

            withContext(Dispatchers.IO) {
                val categoryOnly = tagRepo.getCategoryOnlyTags()
                if (tagName in categoryOnly) return@withContext
                // 精准回滚本次确认写入的标签（包含子标签及其级联父标签）
                val affectedVideoIds = mutableSetOf<String>()
                val stillOwned = tagsForVideos(
                    removed.values.flatten().distinct(),
                ).filter { it.tagName == tagName }.map { it.awemeId }.toSet()
                for ((tag, ids) in cascadedAdded - categoryOnly) {
                    if (ids.isNotEmpty()) {
                        tagRepo.removeTagFromVideos(ids, tag)
                        affectedVideoIds.addAll(ids)
                    }
                    // 如果该父标签此前因级联完全打标而自动进入已处理，连带解除其已处理状态
                    if (tag != tagName && tag in autoProcessedGroupNames) {
                        processedGroupNames.remove(tag)
                        autoProcessedGroupNames.remove(tag)
                    }
                }
                for ((oldTag, ids) in removed - categoryOnly) {
                    for (id in ids.intersect(stillOwned)) {
                        tagRepo.addTag(id, oldTag)
                        affectedVideoIds.add(id)
                    }
                }
                if (affectedVideoIds.isNotEmpty()) {
                    affectedVideoIds.chunked(500).forEach { downloadedVideoDao.decrementTagEditCount(it) }
                }
                groupVideoIds.forEach { id ->
                    val analysis=sessionPendingRows[id]?.analysisId
                    if (analysis!=null) db.attributionDao().discard(analysis)
                    db.reconcile(id,analysis=analysis,undo=tagName==ThresholdComparison.MODIFIER)
                    if (tagName == ThresholdComparison.MODIFIER) {
                        groupThresholdJudgments.remove(id)?.let { tagRepo.restoreBatchThresholdJudgment(it) }
                        sessionPendingRows[id]?.let { pending ->
                            val old = manualThresholdJudgments[id]?.saved
                            db.saveThresholdChoice(pending.analysisId,old?.let {
                                if (it.positive) ThresholdChoice(it.tagId) else ThresholdChoice(below=listOf(it.tagId))
                            })
                        }
                    }
                    recordGroupSource(id, tagName, PreferenceSource.SKIPPED, forceRevision = true)
                    (removed - categoryOnly).filterValues { id in it }.keys.forEach { old ->
                        recordGroupSource(id, old, PreferenceSource.SKIPPED, forceRevision = true)
                    }
                }
                processedGroupNames.remove(tagName)
                manuallyUndoneGroupNames.add(tagName)

                // 恢复相关视频的 pending 记录与清理已写入的 feedback（避免重复写 feedback）
                if (groupVideoIds.isNotEmpty()) {
                    sessionPendingRows.values.filter { it.awemeId in groupVideoIds }.forEach { feedbackDao.deleteByAnalysisId(it.analysisId) }
                    db.tagPreferenceDao().recomputeAll(System.currentTimeMillis())
                    val pendingToRestore = sessionPendingRows.filterKeys { it in groupVideoIds }.values
                    for (pending in pendingToRestore) {
                        pendingDao.upsert(pending.copy(suggestedTags =
                            BatchReviewLogic.reviewableTags(pending.suggestedTags, categoryOnly).joinToString("|")))
                    }
                }
            }


        }
    }

    /**
     * 检查是否有视频已完成其涉及的全部建议分组：
     * 若某条视频的所有建议标签分组都已在 [processedGroupNames] 中，
     * 则调用 [AiTagSuggestionRepository.recordFeedback] 写入逐标签反馈，并从 `ai_tag_suggestion_pending` 删除该行。
     */
    private suspend fun recordGroupSource(
        id: String,
        tagName: String,
        source: PreferenceSource,
        forceRevision: Boolean = false,
    ) {
        val scoped = tagName == "夯" && sessionPendingRows[id]?.analysisId?.let {
            db.videoAiAnalysisDao().getById(it)?.thresholdScopeIds().orEmpty().isNotEmpty()
        } == true
        val rejectedModifier = tagName == ThresholdComparison.MODIFIER && source == PreferenceSource.HUMAN_REMOVE
        val recordedSource = if (rejectedModifier || (scoped && source.isHuman)) PreferenceSource.SKIPPED else source
        val judgment = if (recordedSource.isHuman) PreferenceJudgment.NEGATIVE else PreferenceJudgment.UNKNOWN
        preferenceCases.update(
            id, mapOf(tagName to (judgment to recordedSource)), sessionPendingRows[id]?.analysisId, forceRevision,
        )
    }

    private suspend fun checkAndRecordFeedbacks() {
        val pendingRows = sessionPendingRows.keys.chunked(500).flatMap { pendingDao.getByAwemeIds(it) }
        if (pendingRows.isEmpty()) return

        val allTagEntities = tagRepo.getAvailableTagEntities()
        val tagNameToId = allTagEntities.filterNot { it.categoryOnly }.associate { it.tagName to it.id }
        val categoryOnly = allTagEntities.filter { it.categoryOnly }.mapTo(mutableSetOf()) { it.tagName }

        for (row in pendingRows) {
            val suggestedTags = BatchReviewLogic.reviewableTags(row.suggestedTags, categoryOnly)
            if (suggestedTags.isEmpty() && row.suggestedTags.isNotBlank()) {
                // 仅作分类的建议不会产生人工反馈。
                pendingDao.deleteByAwemeId(row.awemeId)
                continue
            }
            val allProcessed = suggestedTags.all { it in processedGroupNames }
            db.settleAttribution(row.awemeId,row.analysisId,allProcessed)
            if (allProcessed) {
                // 该视频涉及的全部建议分组已处理完
                val actualTags = videoTagDao.getTagsForVideo(row.awemeId)
                val confirmedTagIds = actualTags.mapNotNull { tagNameToId[it] }.toSet()
                aiRepo.recordFeedback(row.analysisId, confirmedTagIds, excludeThresholdModifier = true)
                pendingDao.deleteByAwemeId(row.awemeId)
            }
        }
    }

    /** 点击「开启 LLM 分析」：从候选记录重新核验成员。 */
    fun startBatchAnalysis() {
        val context = getApplication<Application>()
        if (_uiState.value.isAnalyzing || _uiState.value.busyAction != null) return
        if (!AiBatchAnalysisService.isConfigured(context)) {
            _events.tryEmit(BatchTagReviewEvent.ShowAiDisabledHint)
            return
        }
        _uiState.value = _uiState.value.copy(busyAction = "start")
        viewModelScope.launch {
            stateMutex.withLock {
                try {
                    reloadLocked()
                    val videos = withContext(Dispatchers.IO) {
                        val ids = _uiState.value.allVideos.map { it.awemeId }
                        val fresh = videoRepo.getByAwemeIds(ids).associateBy { it.awemeId }
                        val rows = ids.mapNotNull(fresh::get)
                        val excluded = _uiState.value.excludedAwemeIds
                        if (selectionKey == null) BatchReviewLogic.filterVideosForAnalysis(rows, excluded)
                        else rows.filter { it.mediaType == "video" && it.awemeId !in excluded }
                    }
                    if (videos.isEmpty()) {
                        _events.emit(BatchTagReviewEvent.ShowToast("没有待分析的视频"))
                        return@withLock
                    }
                    val session = BatchAnalysisSessionEntity(java.util.UUID.randomUUID().toString(), System.currentTimeMillis(),
                        loadedSourceBatchIds)
                    val started = AiBatchAnalysisService.start(context, videos.map { it.awemeId }, session.id, selectionKey) {
                        db.withTransaction {
                            sessionDao.saveSession(session)
                            sessionDao.saveItems(videos.mapIndexed { index, video ->
                                BatchAnalysisItemEntity(session.id, video.awemeId, index, gson.toJson(video))
                            })
                            videos.map { it.awemeId }.chunked(500).forEach { pendingDao.deleteByAwemeIds(it) }
                            db.attributionDao().prune()
                        }
                    }
                    if (!started) {
                        db.withTransaction {
                            sessionDao.failUnfinished(session.id, "AI 批量任务正在运行，或暂时无法启动分析服务")
                            sessionDao.finish(session.id)
                        }
                        _events.emit(BatchTagReviewEvent.ActionFailed("AI 批量任务正在运行，或暂时无法启动分析服务"))
                    } else {
                        db.withTransaction {
                            sessionDao.deleteOldItems(session.id)
                            sessionDao.deleteOldSessions(session.id)
                        }
                    }
                    reloadLocked()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    _events.emit(BatchTagReviewEvent.ActionFailed(e.message.orEmpty()))
                } finally {
                    _uiState.value = _uiState.value.copy(busyAction = null)
                }
            }
        }
    }

    /**
     * 单个视频更改标签：覆盖写入该视频的标签，并使修改次数计数，沉淀 AI 纠偏反馈，并同步更新建议与分组。
     */
    fun saveSingleVideoTags(
        awemeId: String, newTags: List<String>, thresholdTagId: Long? = null, belowNote: BatchThresholdBelowNote? = null,
        belowEdited: Boolean = false, attribution:AttributionEdit?=null,
    ) {
        edit("save", finishIfClosed = true) {
            withContext(Dispatchers.IO) {
                val categoryOnly = tagRepo.getCategoryOnlyTags()
                val normalizedTags = newTags.map { it.trim() }.filter { it.isNotEmpty() && it !in categoryOnly }.distinct()
                check(videoRepo.getByAwemeIds(listOf(awemeId)).isNotEmpty()) { "视频记录不存在" }
                val analysis=sessionPendingRows[awemeId]?.analysisId
                analysis?.let { db.attributionDao().discard(it) }
                val changed = tagRepo.setTagsAsUserEdit(awemeId, normalizedTags, includeModifierFeedback = false,
                    attribution=attribution,analysisId=analysis)
                updateManualThresholdJudgment(awemeId, normalizedTags, thresholdTagId, belowNote, belowEdited)
                sessionPendingRows[awemeId]?.analysisId?.let { id ->
                    val accepted = ThresholdComparison.MODIFIER in normalizedTags
                    val below = manualThresholdJudgments[awemeId]?.saved?.takeUnless { it.positive }?.tagId
                    db.saveThresholdChoice(id,ThresholdChoice(thresholdTagId.takeIf { accepted },
                        listOfNotNull(below),accepted,below!=null))
                }
                val modifier = ThresholdComparison.MODIFIER
                if (modifier !in normalizedTags && belowNote != null) {
                    _uiState.value.groups.firstOrNull { it.tagName == modifier && !it.isProcessed }?.let { group ->
                        val selected = groupSelections[modifier] ?: group.selectedAwemeIds
                        groupSelections[modifier] = (selected - awemeId).toMutableSet()
                    }
                }
                if (!changed && attribution==null) return@withContext
                for ((group, tags) in appliedCascadedTagsByGroup.toMap()) {
                    appliedCascadedTagsByGroup[group] = tags.mapValues { (_, ids) -> ids - awemeId }
                }
                for ((group, tags) in removedTagsByGroup.toMap()) {
                    removedTagsByGroup[group] = tags.mapValues { (_, ids) -> ids - awemeId }
                }

                val pendingRow = sessionPendingRows[awemeId]
                if (pendingRow != null) {
                    val allTagEntities = tagRepo.getAvailableTagEntities()
                    val tagNameToId = allTagEntities.associate { it.tagName to it.id }
                    val confirmedTagIds = normalizedTags.mapNotNull { tagNameToId[it] }.toSet()
                    aiRepo.recordFeedback(pendingRow.analysisId, confirmedTagIds, excludeThresholdModifier = true)
                    pendingDao.deleteByAwemeId(awemeId)

                    // 同步更新内存 sessionPendingRows，使得重算分组时自动反映该视频的最新分类归属
                    sessionPendingRows[awemeId] = pendingRow.copy(suggestedTags = normalizedTags.joinToString("|"))
                    currentSession?.let { sessionDao.setReviewTags(it.id, awemeId, normalizedTags.joinToString("|")) }
                }

                // 清理不在新标签列表中的已选手势
                for ((tagName, set) in groupSelections) {
                    if (tagName !in normalizedTags) {
                        set.remove(awemeId)
                    }
                }
            }

        }
    }

    private suspend fun updateManualThresholdJudgment(
        id: String, tags: List<String>, positiveTagId: Long?, below: BatchThresholdBelowNote?, belowEdited: Boolean,
    ) {
        val modifier = ThresholdComparison.MODIFIER
        val positive = modifier in tags
        val previous = manualThresholdJudgments[id] ?: groupThresholdJudgments[id]
        val note = below?.takeIf { !positive && (modifier in _uiState.value.videoSuggestedTags[id].orEmpty() || id in _uiState.value.nearIds) }
            ?.let { validateThresholdBelowNote(id, it, tags) }
        val tagId = if (positive) positiveTagId else note?.tagId
        if (positive || belowEdited || below != null) {
            if (note == null) thresholdBelowNotes.remove(id) else thresholdBelowNotes[id] = note
        }
        if (previous?.saved?.let { it.positive == positive && it.tagId == tagId && it.reason == note?.reason.orEmpty() } == true) return
        if (previous?.saved?.positive == false && !positive && below == null && !belowEdited) return
        if (previous != null) {
            tagRepo.restoreBatchThresholdJudgment(previous)
            manualThresholdJudgments.remove(id)
            groupThresholdJudgments.remove(id)
        }
        tagId?.let {
            tagRepo.recordBatchThresholdJudgment(id, it, positive, note?.reason.orEmpty(), suggestedThresholdTagId(id))
                ?.let { change -> manualThresholdJudgments[id] = change }
        }
    }

    fun deleteSingleVideo(video: DownloadedVideoEntity) {
        if (_uiState.value.isAnalyzing || _uiState.value.sessionVideos.none { it.awemeId == video.awemeId }) return
        edit("delete", finishIfClosed = true) {
            val id = video.awemeId
            val session = checkNotNull(sessionDao.latestSession()?.takeIf { it.id == currentSession?.id && it.finished }) {
                "分析进行中或会话已更新，请稍后重试"
            }
            withContext(Dispatchers.IO) {
                videoRepo.deleteConfirmedLocalVideo(video)
                pendingDao.deleteByAwemeId(id)
                db.attributionDao().prune()
                db.reconcile(id)
                sessionDao.deleteItem(session.id, id)
            }
            sessionPendingRows.remove(id)
            knownSuccessfulIds.remove(id)
            thresholdBelowNotes.remove(id)
            groupThresholdJudgments.remove(id)
            manualThresholdJudgments.remove(id)
            groupSelections.values.forEach { it.remove(id) }
            for ((tag, records) in appliedCascadedTagsByGroup.toMap()) {
                appliedCascadedTagsByGroup[tag] = records.mapValues { (_, ids) -> ids - id }
            }
            for ((tag, records) in removedTagsByGroup.toMap()) {
                removedTagsByGroup[tag] = records.mapValues { (_, ids) -> ids - id }
            }
        }
    }

    fun setLogSheetVisible(visible: Boolean) {
        _uiState.value = _uiState.value.copy(isLogSheetVisible = visible)
    }

    fun clearLogs() {
        com.blitz.downloader.llm.AiAnalysisLogStore.clear()
    }

}
