package com.blitz.downloader.activity

import com.blitz.downloader.model.CompositeScope
import com.blitz.downloader.model.AttributionEdit
import com.blitz.downloader.dialog.AttributionButton
import com.blitz.downloader.dialog.rememberAttribution

import com.blitz.downloader.ui.AiAnalysisLogSheet
import android.os.Bundle
import com.blitz.downloader.data.DownloadedMediaReadResolver
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog as ComposeAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.blitz.downloader.R
import com.blitz.downloader.data.db.BatchAnalysisItemEntity
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.dialog.rememberCheckedTags
import com.blitz.downloader.model.TagHierarchy
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitz.downloader.viewmodel.BatchTagReviewEvent
import com.blitz.downloader.viewmodel.BatchTagReviewUiState
import com.blitz.downloader.viewmodel.BatchTagReviewViewModel
import com.blitz.downloader.viewmodel.TagReviewGroup
import com.blitz.downloader.viewmodel.BatchThresholdBelowNote
import com.blitz.downloader.model.ThresholdComparison
import androidx.compose.material3.OutlinedTextField
import com.blitz.downloader.llm.TagChangeSuggestion
import com.blitz.downloader.llm.TagChangeSuggestions

/**
 * 批量下载后的 AI 标签整理页面（Compose / Material 3）。
 *
 * 遵循项目「新增 UI 一律 Compose」约定。
 * 加载最近两个批次的未打标视频，保留本次成功与失败结果，提供批量 LLM 分析入口、
 * 按建议标签分组批量确认/跳过、单视频取消勾选与按修改次数筛选。
 */
/**
 * 跟踪批量标签整理页面的会话打开状态，供管理页返回时触发列表刷新。
 */
object BatchTagReviewResultState {
    @Volatile
    private var needsRefresh = false

    fun notifyOpened() {
        needsRefresh = true
    }

    fun consumeNeedsRefresh(): Boolean {
        return if (needsRefresh) {
            needsRefresh = false
            true
        } else {
            false
        }
    }
}

class BatchTagReviewActivity : ComponentActivity() {

    private val viewModel: BatchTagReviewViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_OK)
        BatchTagReviewResultState.notifyOpened()
        setContent {
            BlitzTheme {
                BatchTagReviewScreen(
                    viewModel = viewModel,
                    onBackClick = {
                        setResult(RESULT_OK)
                        finish()
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BatchTagReviewScreen(
    viewModel: BatchTagReviewViewModel,
    onBackClick: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    var showPreviewSheet by rememberSaveable { mutableStateOf(false) }
    var editingVideo by remember { mutableStateOf<DownloadedVideoEntity?>(null) }
    var videoToDelete by remember { mutableStateOf<DownloadedVideoEntity?>(null) }

    LaunchedEffect(viewModel) {
        viewModel.events.collectLatest { event ->
            when (event) {
                is BatchTagReviewEvent.ShowAiDisabledHint -> {
                    AlertDialog.Builder(context)
                        .setTitle(R.string.tag_edit_ai_suggest_button)
                        .setMessage(R.string.batch_tag_review_ai_disabled_hint)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
                is BatchTagReviewEvent.ValidationCompleted -> {
                    snackbarHostState.showSnackbar(if (event.conflictCount == 0)
                        context.getString(R.string.batch_review_validation_passed)
                    else context.getString(R.string.batch_review_validation_conflicts, event.conflictCount))
                }
                is BatchTagReviewEvent.ValidationOutdated -> {
                    snackbarHostState.showSnackbar(context.getString(R.string.batch_review_validation_outdated))
                }
                is BatchTagReviewEvent.ActionDone -> {
                    val message = when (event.action) {
                        "confirm" -> context.getString(R.string.batch_review_confirmed, event.count)
                        "skip" -> context.getString(R.string.batch_review_skipped)
                        "undo" -> context.getString(R.string.batch_review_undone)
                        "selection" -> context.getString(R.string.batch_review_selected, event.count)
                        "delete" -> context.getString(R.string.batch_review_video_deleted)
                        else -> context.getString(R.string.batch_review_saved)
                    }
                    snackbarHostState.showSnackbar(message)
                }
                is BatchTagReviewEvent.ActionFailed -> {
                    snackbarHostState.showSnackbar(context.getString(R.string.batch_review_action_failed, event.reason))
                }
                is BatchTagReviewEvent.ShowToast -> {
                    snackbarHostState.showSnackbar(event.message)
                }
            }
        }
    }

    if (showPreviewSheet) {
        CandidateVideosPreviewSheet(
            videos = uiState.allVideos,
            excludedIds = uiState.excludedAwemeIds,
            isAnalyzing = uiState.isAnalyzing,
            onToggleExclusion = { awemeId -> viewModel.toggleVideoExclusion(awemeId) },
            onRestoreAll = { viewModel.restoreAllExcludedVideos() },
            onDismiss = { showPreviewSheet = false },
        )
    }

    if (uiState.isLogSheetVisible) {
        AiAnalysisLogSheet(
            logs = uiState.logs,
            onDismiss = { viewModel.setLogSheetVisible(false) },
            onClearLogs = { viewModel.clearLogs() },
        )
    }

    if (editingVideo != null) {
        val targetVideo = editingVideo!!
        SingleVideoTagEditSheet(
            video = targetVideo,
            analysis = uiState.analysisItems.find { it.awemeId==targetVideo.awemeId }?.analysisId,
            allTags = uiState.allTags,
            currentTags = uiState.videoExistingTags[targetVideo.awemeId].orEmpty(),
            suggestedTags = uiState.videoSuggestedTags[targetVideo.awemeId].orEmpty(),
            near = targetVideo.awemeId in uiState.nearIds,
            tagChanges = uiState.videoTagChanges[targetVideo.awemeId].orEmpty(),
            parentMap = uiState.parentMap,
            tagCategories = uiState.tagCategories,
            thresholdTagIds = uiState.thresholdTagIds,
            initialAttribution = uiState.thresholdAttributions[targetVideo.awemeId],
            initialBelowNote = uiState.thresholdBelowNotes[targetVideo.awemeId],
            isBusy = uiState.busyAction != null,
            canDelete = !uiState.isAnalyzing,
            onDelete = { videoToDelete = targetVideo },
            onSave = { awemeId, newTags, attribution, below, belowEdited, edit ->
                viewModel.saveSingleVideoTags(awemeId, newTags, attribution, below, belowEdited,edit)
                editingVideo = null
            },
            onDismiss = { editingVideo = null },
            onPlayVideo = {
                if (DownloadedMediaReadResolver(context).status(targetVideo.filePath) != DownloadedMediaReadResolver.Status.READABLE) {
                    Toast.makeText(context, R.string.player_file_not_found, Toast.LENGTH_SHORT).show()
                } else {
                    viewModel.markVideoWatched(targetVideo.awemeId)
                    val intent = VideoPlayerActivity.createFileIntent(
                        context = context,
                        filePath = targetVideo.filePath,
                        title = targetVideo.desc.trim().ifBlank { targetVideo.userName.ifBlank { targetVideo.awemeId } },
                        subtitle = targetVideo.userName,
                    )
                    context.startActivity(intent)
                }
            },
        )
    }

    videoToDelete?.let { video ->
        ComposeAlertDialog(
            onDismissRequest = { videoToDelete = null },
            title = { Text(stringResource(R.string.batch_review_delete_video_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(video.desc.trim().ifBlank { video.userName.ifBlank { video.awemeId } }, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    Text(stringResource(R.string.manage_confirm_delete_msg, 1))
                }
            },
            confirmButton = {
                TextButton(
                    enabled = uiState.busyAction == null && !uiState.isAnalyzing,
                    onClick = {
                        videoToDelete = null
                        editingVideo = null
                        viewModel.deleteSingleVideo(video)
                    },
                    modifier = Modifier.testTag("review_delete_confirm"),
                ) { Text(stringResource(R.string.batch_review_delete_video), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { videoToDelete = null }, modifier = Modifier.testTag("review_delete_cancel")) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    val onPlayVideo: (TagReviewGroup, DownloadedVideoEntity) -> Unit = remember(viewModel, context) {
        { group, currentVideo ->
            if (DownloadedMediaReadResolver(context).status(currentVideo.filePath) != DownloadedMediaReadResolver.Status.READABLE) {
                Toast.makeText(context, R.string.player_file_not_found, Toast.LENGTH_SHORT).show()
            } else {
                viewModel.markVideoWatched(currentVideo.awemeId)
                val videos = group.videos
                val position = videos.indexOfFirst { it.awemeId == currentVideo.awemeId }.coerceAtLeast(0)
                val intent = VideoPlayerActivity.createListFileIntent(
                    context = context,
                    filePaths = ArrayList(videos.map { it.filePath }),
                    titles = ArrayList(videos.map { it.desc.trim().ifBlank { it.userName.ifBlank { it.awemeId } } }),
                    subtitles = ArrayList(videos.map { it.userName }),
                    position = position,
                    awemeIds = ArrayList(videos.map { it.awemeId }),
                )
                context.startActivity(intent)
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.batch_tag_review_title),
                        fontWeight = FontWeight.Bold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            painter = painterResource(R.drawable.ic_back_arrow),
                            contentDescription = "Back",
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = { viewModel.setLogSheetVisible(true) },
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_analysis_log),
                            contentDescription = stringResource(R.string.batch_tag_review_log_entry),
                        )
                    }
                    IconButton(
                        onClick = { showPreviewSheet = true },
                        enabled = !uiState.isAnalyzing && uiState.busyAction == null,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_preview_eye),
                            contentDescription = stringResource(R.string.batch_tag_review_preview_entry),
                            modifier = Modifier.let {
                                if (uiState.isAnalyzing || uiState.busyAction != null) {
                                    it.alpha(0.38f)
                                } else it
                            },
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (uiState.isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (uiState.allVideos.isEmpty() && uiState.sessionVideos.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(if (uiState.fromSelection) R.string.review_selection_empty else R.string.batch_tag_review_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                BatchHeaderSection(
                    uiState = uiState,
                    onStartLlm = { viewModel.startBatchAnalysis() },
                    onOpenPreview = { showPreviewSheet = true },
                    onValidate = viewModel::validateTags,
                )

                BatchBorderlineList(uiState.analysisItems.mapNotNull { it.analysisId }.toSet(),
                    uiState.analysisItems.firstOrNull()?.sessionId) { id ->
                    editingVideo=(uiState.sessionVideos+uiState.allVideos).find { it.awemeId==id }
                }
                GroupsListSection(
                    uiState = uiState,
                    onSaveBelowNote = viewModel::saveThresholdBelowNote,
                    onToggleVideo = { tag, id -> viewModel.toggleVideoSelection(tag, id) },
                    onInvertSelection = { viewModel.invertGroupSelection(it) },
                    onConfirmGroup = { viewModel.confirmGroup(it) },
                    onSkipGroup = { viewModel.skipGroup(it) },
                    onUndoGroup = { viewModel.undoGroup(it) },
                    onPlayVideo = onPlayVideo,
                    onEditVideo = { editingVideo = it },
                )
            }
        }
    }
}

@Composable
private fun ValidateTagsButton(uiState: BatchTagReviewUiState, onValidate: () -> Unit, modifier: Modifier) {
    OutlinedButton(onClick = onValidate, enabled = uiState.canValidateTags, modifier = modifier) {
        Text(stringResource(if (uiState.busyAction == "validate")
            R.string.batch_review_validating else R.string.batch_review_validate))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BatchHeaderSection(
    uiState: BatchTagReviewUiState,
    onStartLlm: () -> Unit,
    onOpenPreview: () -> Unit,
    onValidate: () -> Unit,
) {
    val totalCount = uiState.allVideos.size
    val excludedCount = uiState.excludedAwemeIds.size
    val activeCount = totalCount - excludedCount

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = when {
                    uiState.isReviewCompleted -> {
                        stringResource(
                            R.string.batch_tag_review_total_items_completed,
                            uiState.sessionVideos.size,
                        )
                    }
                    uiState.sessionVideos.isNotEmpty() -> {
                        stringResource(R.string.batch_review_session_count, uiState.sessionVideos.size, activeCount)
                    }
                    excludedCount > 0 -> {
                        stringResource(
                            R.string.batch_tag_review_total_items_with_excluded,
                            totalCount,
                            activeCount,
                            excludedCount,
                        )
                    }
                    uiState.fromSelection -> stringResource(R.string.review_selected_count, totalCount)
                    else -> {
                        stringResource(
                            R.string.batch_tag_review_total_items,
                            totalCount,
                            uiState.latestBatchCount,
                            uiState.prevBatchUnlabeledCount,
                        )
                    }
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(12.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Button(
                    onClick = onStartLlm,
                    enabled = !uiState.isAnalyzing && uiState.busyAction == null && activeCount > 0,
                ) {
                    Text(
                        text = if (uiState.isAnalyzing) {
                            stringResource(R.string.batch_tag_review_llm_running)
                        } else {
                            stringResource(R.string.batch_tag_review_start_llm)
                        },
                    )
                }

                OutlinedButton(
                    onClick = onOpenPreview,
                    enabled = !uiState.isAnalyzing && uiState.busyAction == null,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_preview_eye),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.batch_tag_review_btn_preview))
                }
                ValidateTagsButton(uiState, onValidate, Modifier.testTag("review_validate"))
            }

            if (uiState.isAnalyzing && uiState.analysisItems.any { !it.isTerminal } && uiState.analysisProgress.total > 0) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(
                            R.string.batch_tag_review_llm_progress_format,
                            uiState.analysisProgress.done,
                            uiState.analysisProgress.total,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "${(uiState.analysisProgress.done.toFloat() / uiState.analysisProgress.total.toFloat() * 100).toInt()}%",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = {
                        uiState.analysisProgress.done.toFloat() / uiState.analysisProgress.total.toFloat()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.batch_review_open_video_edit_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
            )
        }
    }
}

@Composable
private fun GroupsListSection(
    uiState: BatchTagReviewUiState,
    onSaveBelowNote: (String, BatchThresholdBelowNote?) -> Unit,
    onToggleVideo: (String, String) -> Unit,
    onInvertSelection: (String) -> Unit,
    onConfirmGroup: (String) -> Unit,
    onSkipGroup: (String) -> Unit,
    onUndoGroup: (String) -> Unit,
    onPlayVideo: (TagReviewGroup, DownloadedVideoEntity) -> Unit,
    onEditVideo: (DownloadedVideoEntity) -> Unit,
) {
    var groupToUndo by remember { mutableStateOf<String?>(null) }
    var reasons by remember { mutableStateOf(emptyList<TagChangeSuggestion>()) }
    var belowVideoId by rememberSaveable { mutableStateOf<String?>(null) }
    var viewingBelowReason by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    belowVideoId?.let { id ->
        val note = uiState.thresholdBelowNotes[id]
        val suggested = uiState.videoTagChanges[id].orEmpty().firstNotNullOfOrNull { it.thresholdTag }
        if (viewingBelowReason) {
            note?.let {
                val tag = uiState.thresholdTagIds.entries.firstOrNull { entry -> entry.value == note.tagId }?.key
                ComposeAlertDialog(onDismissRequest = { belowVideoId = null },
                    title = { Text(if (tag == null) "未达到夯门槛的原因" else "$tag × 夯 · 略低原因") },
                    text = { Text(com.blitz.downloader.model.ThresholdBasis.evidence(note.reason), Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) },
                    confirmButton = { TextButton(onClick = { belowVideoId = null }) { Text("关闭") } },
                )
            }
        } else {
            val candidates = uiState.videoExistingTags[id].orEmpty() + listOfNotNull(suggested)
            ThresholdBelowDialog(
                videoId = id, choices = uiState.thresholdTagIds.filterKeys { it in candidates }, note = note,
                suggestedTagId = uiState.thresholdTagIds[suggested],
                onSave = { edited -> onSaveBelowNote(id, edited); belowVideoId = null },
                onDismiss = { belowVideoId = null },
            )
        }
    }
    if (reasons.isNotEmpty()) {
        ComposeAlertDialog(
            onDismissRequest = { reasons = emptyList() },
            title = { Text(stringResource(R.string.batch_review_ai_reasons)) },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    reasons.forEach { Text(it.description(), modifier = Modifier.testTag("review_reason_text")) }
                }
            },
            confirmButton = {
                TextButton(onClick = { reasons = emptyList() }) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }
    if (groupToUndo != null) {
        val tagName = groupToUndo!!
        ComposeAlertDialog(
            onDismissRequest = { groupToUndo = null },
            title = { Text(stringResource(R.string.batch_tag_review_undo_title)) },
            text = { Text(stringResource(R.string.batch_tag_review_undo_message, tagName)) },
            confirmButton = {
                Button(
                    onClick = {
                        groupToUndo = null
                        onUndoGroup(tagName)
                    },
                ) {
                    Text(stringResource(R.string.batch_tag_review_undo_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { groupToUndo = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    val failedIds = uiState.analysisItems.filter { it.status == BatchAnalysisItemEntity.FAILED }.map { it.awemeId }.toSet()
    val failedVideos = uiState.sessionVideos.filter { it.awemeId in failedIds }
    val zeroSuggestionIds = uiState.analysisItems.filter {
        it.status == BatchAnalysisItemEntity.SUCCEEDED && it.analysisId != null && it.suggestedTags.isBlank()
    }.map { it.awemeId }.toSet()
    val zeroSuggestionVideos = uiState.sessionVideos.filter { it.awemeId in zeroSuggestionIds }
    val entries = buildList<Pair<String, TagReviewGroup?>> {
        // 保存标签时保持该 item 和 key，避免 LazyColumn 把滚动锚点切到失败区域。
        if (uiState.isReviewCompleted) add("all" to null)
        uiState.groups.filter { !it.isProcessed }.forEach { add("unprocessed_${it.tagName}" to it) }
        if (!uiState.isReviewCompleted && zeroSuggestionVideos.isNotEmpty()) add("zero_suggestions" to null)
        if (failedVideos.isNotEmpty()) add("failed" to null)
        // 已处理组保留状态及渲染实现，但不加入列表；统一从“全部”中复查与编辑。
    }
    if (entries.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = when {
                    uiState.isAnalyzing -> stringResource(R.string.batch_tag_review_llm_running)
                    uiState.isReviewCompleted -> stringResource(R.string.batch_tag_review_all_done)
                    else -> "暂无建议标签分组（请点击「开启 LLM 分析」获取 AI 建议）"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().testTag("review_list"),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                horizontal = 16.dp,
                vertical = 8.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 使用稳定的区域/分组 key，编辑标签时保持列表滚动位置。
            items(
                items = entries,
                key = { it.first },
            ) { (key, group) ->
                if (group == null) {
                    val (videos, title) = when (key) {
                        "all" -> uiState.sessionVideos to R.string.batch_review_all
                        "zero_suggestions" -> zeroSuggestionVideos to R.string.batch_review_zero_suggestions
                        else -> failedVideos to R.string.batch_review_failed
                    }
                    ResultVideosCard(
                        sectionKey = key,
                        title = stringResource(title, videos.size),
                        videos = videos,
                        uiState = uiState,
                        onPlayVideo = { video -> onPlayVideo(TagReviewGroup(key, videos, emptySet(), true), video) },
                        onEditVideo = onEditVideo,
                        onShowReasons = { reasons = it },
                        onShowBelowReason = { id -> viewingBelowReason = true; belowVideoId = id },
                    )
                } else TagGroupCard(
                    group = group,
                    analysisIds = uiState.analysisItems.associate { it.awemeId to it.analysisId },
                    busy = uiState.busyAction != null,
                    onToggleVideo = { awemeId -> onToggleVideo(group.tagName, awemeId) },
                    onInvertSelection = { onInvertSelection(group.tagName) },
                    onConfirm = { onConfirmGroup(group.tagName) },
                    onSkip = { onSkipGroup(group.tagName) },
                    onUndo = { groupToUndo = group.tagName },
                    onPlayVideo = { video -> onPlayVideo(group, video) },
                    onEditVideo = onEditVideo,
                    onShowReason = { reasons = listOf(it) },
                    belowReasons = uiState.thresholdBelowNotes,
                    belowEligibleIds = uiState.videoSuggestedTags.filterValues { ThresholdComparison.MODIFIER in it }.keys,
                    nearIds = uiState.nearIds,
                    quickBelow = { id ->
                        val name = uiState.videoTagChanges[id].orEmpty().firstNotNullOfOrNull { it.thresholdTag }
                        uiState.thresholdTagIds[name]?.let {
                            onSaveBelowNote(id,BatchThresholdBelowNote(it,com.blitz.downloader.model.ThresholdBasis.OVERALL_VALUE))
                        }
                    },
                    onEditBelowReason = { id -> viewingBelowReason = false; belowVideoId = id },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TagGroupCard(
    group: TagReviewGroup,
    analysisIds: Map<String,Long?>,
    busy: Boolean,
    onToggleVideo: (String) -> Unit,
    onInvertSelection: () -> Unit,
    onConfirm: () -> Unit,
    onSkip: () -> Unit,
    onUndo: () -> Unit,
    onPlayVideo: (DownloadedVideoEntity) -> Unit,
    onEditVideo: (DownloadedVideoEntity) -> Unit,
    onShowReason: (TagChangeSuggestion) -> Unit,
    belowReasons: Map<String, BatchThresholdBelowNote>,
    belowEligibleIds: Set<String>,
    nearIds: Set<String>,
    quickBelow: (String)->Unit,
    onEditBelowReason: (String) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("review_group_${group.tagName}")
            .then(
                if (group.isProcessed) {
                    Modifier.combinedClickable(
                        onClick = { /* no-op */ },
                        onLongClick = { if (!busy) onUndo() },
                    )
                } else {
                    Modifier
                }
            ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (group.isProcessed) {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(
                        R.string.batch_tag_review_group_title,
                        group.tagName,
                        group.videos.size,
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                if (group.isProcessed) {
                    val badgeText = if (group.taggedAwemeIds.size < group.videos.size) {
                        "已打标 ${group.taggedAwemeIds.size}/${group.videos.size} (长按撤销)"
                    } else {
                        stringResource(R.string.batch_tag_review_group_processed_badge)
                    }
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .background(
                                MaterialTheme.colorScheme.primaryContainer,
                                RoundedCornerShape(4.dp),
                            )
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }

            if (!group.isProcessed) {
                Spacer(modifier = Modifier.height(8.dp))
                if (group.tagChanges.values.any { it.action == "replace" }) {
                    Text(
                        stringResource(R.string.ai_replacement_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = if (busy) stringResource(R.string.batch_review_processing)
                        else stringResource(R.string.batch_review_selected, group.selectedAwemeIds.size),
                    style = MaterialTheme.typography.labelMedium,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = onSkip,
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.batch_tag_review_skip_group),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = onInvertSelection,
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.batch_tag_review_invert_selection),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = onConfirm,
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    ) {
                        Text(
                            text = stringResource(if (group.tagChanges.values.any { it.action == "replace" })
                                R.string.ai_confirm_replacement else R.string.batch_tag_review_confirm_group),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // 视频网格列表：固定一行 3 个
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val chunkedVideos = group.videos.chunked(3)
                chunkedVideos.forEach { rowVideos ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowVideos.forEach { video ->
                            val isChecked = group.selectedAwemeIds.contains(video.awemeId)
                            val isTagged = group.taggedAwemeIds.contains(video.awemeId)
                            Column(modifier = Modifier.weight(1f)) {
                                VideoItemThumbnail(
                                    video = video,
                                    isChecked = isChecked,
                                    isProcessed = group.isProcessed,
                                    isTagged = isTagged,
                                    onToggle = { if (!busy) onToggleVideo(video.awemeId) },
                                    onPlay = { onPlayVideo(video) },
                                    onEdit = { if (!busy) onEditVideo(video) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (group.tagName==ThresholdComparison.MODIFIER && video.awemeId in nearIds)
                                    Text("临界 · 请核实",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
                                analysisIds[video.awemeId]?.let {
                                    if(group.tagName==ThresholdComparison.MODIFIER) AttributionSummary(it)
                                    ReviewDiagnosticAction(it)
                                }
                                group.tagChanges[video.awemeId]?.let { change ->
                                    ReviewCardAction(stringResource(R.string.batch_review_view_reason)) { onShowReason(change) }
                                }
                                if (group.tagName == ThresholdComparison.MODIFIER && !group.isProcessed && !isChecked &&
                                    video.awemeId in belowEligibleIds) {
                                    val note = belowReasons[video.awemeId]
                                    if (group.tagChanges[video.awemeId]?.thresholdTag!=null && note==null)
                                        ReviewCardAction("整体审美未达标",enabled=!busy) { quickBelow(video.awemeId) }
                                    if (note?.reason==com.blitz.downloader.model.ThresholdBasis.OVERALL_VALUE)
                                        Text("已标略低 · 待确认",style=MaterialTheme.typography.bodySmall)
                                    ReviewCardAction(editBelowReasonLabel(note), enabled = !busy) {
                                        onEditBelowReason(video.awemeId)
                                    }
                                }
                            }
                        }
                        repeat(3 - rowVideos.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

// 与管理页高频标签共用六色多巴胺配色，标签按名称排序后循环取色。
private val ReviewTagPalette = intArrayOf(
    R.color.dopamine_chip_magenta,
    R.color.dopamine_chip_orange,
    R.color.dopamine_yellow,
    R.color.dopamine_fourth_green,
    R.color.dopamine_chip_teal,
    R.color.dopamine_chip_purple,
)

@Composable
private fun ReviewCardAction(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 28.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        )
    }
}

@Composable
private fun ReviewDiagnosticAction(analysisId: Long) {
    val context = LocalContext.current
    ReviewCardAction("漏判诊断") { openDiagnostic(context, analysisId) }
}

private fun editBelowReasonLabel(note: BatchThresholdBelowNote?) =
    if (note == null) "填写略低原因" else "编辑略低原因"

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThresholdAttributionOptions(choices: Map<String, Long>, selected: Long?, onSelect: (Long?) -> Unit) {
    if (choices.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        choices.forEach { (name, id) ->
            FilterChip(selected == id, onClick = { onSelect(id) }, label = { Text(name) },
                modifier = Modifier.testTag("review_attribution_$name"))
        }
        FilterChip(selected == null, onClick = { onSelect(null) }, label = { Text("不归因") })
    }
}

@Composable
private fun ThresholdBelowDialog(
    videoId: String, choices: Map<String, Long>, note: BatchThresholdBelowNote?, suggestedTagId: Long?,
    onSave: (BatchThresholdBelowNote?) -> Unit, onDismiss: () -> Unit,
) {
    var reason by rememberSaveable(videoId) { mutableStateOf(com.blitz.downloader.model.ThresholdBasis.text(note?.reason.orEmpty())) }
    var tagId by rememberSaveable(videoId) {
        mutableStateOf(if (note != null) note.tagId else suggestedTagId?.takeIf { it in choices.values } ?: choices.values.singleOrNull())
    }
    val limit = ThresholdComparison.MAX_REASON
    ComposeAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("未达到夯门槛的原因") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (choices.isNotEmpty()) {
                    Text("归因", style = MaterialTheme.typography.labelLarge)
                    ThresholdAttributionOptions(choices, tagId) { tagId = it }
                }
                Text("选好归因后可以留空，按整体审美未达标记录。仅在确认分组或保存标签后生效。",style=MaterialTheme.typography.bodySmall)
                OutlinedTextField(reason, { reason = it }, modifier = Modifier.fillMaxWidth(),
                    label = { Text("具体原因") }, minLines = 3, maxLines = 5,
                    isError = reason.length > limit, supportingText = { Text("${reason.length} / $limit") })
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(BatchThresholdBelowNote(tagId?.takeIf { it in choices.values }, reason.trim())) },
                enabled = (reason.isNotBlank() || tagId in choices.values) && reason.length <= limit) { Text(if (reason.isBlank()) "整体审美未达标" else "保存原因") }
        },
        dismissButton = {
            Row {
                if (note != null) TextButton(onClick = { onSave(null) }) { Text("移除原因") }
                TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResultVideosCard(
    sectionKey: String,
    title: String,
    videos: List<DownloadedVideoEntity>,
    uiState: BatchTagReviewUiState,
    onPlayVideo: (DownloadedVideoEntity) -> Unit,
    onEditVideo: (DownloadedVideoEntity) -> Unit,
    onShowReasons: (List<TagChangeSuggestion>) -> Unit,
    onShowBelowReason: (String) -> Unit,
) {
    val results = uiState.analysisItems.associateBy { it.awemeId }
    Card(modifier = Modifier.fillMaxWidth().testTag("review_$sectionKey")) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            videos.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { video ->
                        val result = results[video.awemeId]
                        val hasConflict = video.awemeId in uiState.conflictingVideoIds
                        val conflictDescription = stringResource(R.string.batch_review_tag_conflict)
                        Column(modifier = Modifier.weight(1f)
                            .testTag("review_${sectionKey}_${video.awemeId}")
                            .background(if (hasConflict) MaterialTheme.colorScheme.errorContainer else Color.Transparent,
                                RoundedCornerShape(8.dp))
                            .semantics { if (hasConflict) stateDescription = conflictDescription }
                            .padding(4.dp)) {
                            VideoItemThumbnail(video, false, true, video.tagEditCount > 0,
                                onToggle = {}, onPlay = { onPlayVideo(video) },
                                onEdit = { if (uiState.busyAction == null) onEditVideo(video) },
                                showCaption = false,
                            )
                            result?.analysisId?.let { ReviewDiagnosticAction(it) }
                            val changes = uiState.videoTagChanges[video.awemeId].orEmpty()
                            if (changes.isNotEmpty()) {
                                ReviewCardAction(stringResource(R.string.batch_review_view_reason)) { onShowReasons(changes) }
                            }
                            if (video.awemeId in uiState.thresholdBelowNotes) {
                                ReviewCardAction("查看略低原因") { onShowBelowReason(video.awemeId) }
                            }
                            Text(
                                text = stringResource(R.string.batch_review_author,
                                    video.userName.trim().ifBlank { stringResource(R.string.batch_review_unknown_author) }),
                                modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                stringResource(if (result?.status == BatchAnalysisItemEntity.FAILED)
                                    R.string.batch_review_status_failed else R.string.batch_review_status_succeeded),
                                style = MaterialTheme.typography.labelMedium,
                                color = when {
                                    hasConflict -> MaterialTheme.colorScheme.onErrorContainer
                                    result?.status == BatchAnalysisItemEntity.FAILED -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.primary
                                },
                            )
                            if (!result?.error.isNullOrBlank()) Text(result!!.error, maxLines = 2,
                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                            result?.analysisId?.let { AttributionSummary(it) }
                            val tags = uiState.videoExistingTags[video.awemeId].orEmpty().sorted()
                            Text(
                                text = stringResource(if (tags.isEmpty()) R.string.batch_review_no_tags else R.string.batch_review_selected_tags),
                                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                tags.forEachIndexed { index, tag ->
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = colorResource(ReviewTagPalette[index % ReviewTagPalette.size]),
                                        contentColor = Color(0xFF212121),
                                    ) {
                                        Text(
                                            text = tag,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            if (ThresholdComparison.MODIFIER in tags) {
                                val id = uiState.thresholdAttributions[video.awemeId]
                                tags.firstOrNull { id != null && uiState.thresholdTagIds[it] == id }?.let { tag ->
                                    Text("归因为「$tag」", modifier = Modifier.padding(top = 4.dp),
                                        style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            TextButton(onClick = { onEditVideo(video) }, enabled = uiState.busyAction == null) {
                                Text(stringResource(R.string.batch_review_edit_tags))
                            }
                        }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VideoItemThumbnail(
    video: DownloadedVideoEntity,
    isChecked: Boolean,
    isProcessed: Boolean,
    isTagged: Boolean = false,
    onToggle: () -> Unit,
    onPlay: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
    showCaption: Boolean = true,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val coverFile = remember(context, video.coverPath) { DownloadedMediaReadResolver(context).model(video.coverPath) }

    val borderColor = when {
        !isProcessed && isChecked -> MaterialTheme.colorScheme.primary
        isProcessed && isTagged -> MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isProcessed) 0.5f else 1f)
    }
    val borderWidth = if ((!isProcessed && isChecked) || (isProcessed && isTagged)) 2.dp else 1.dp

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .border(
                width = borderWidth,
                color = borderColor,
                shape = RoundedCornerShape(8.dp),
            )
            .combinedClickable(
                onClick = {
                    if (!isProcessed) {
                        onToggle()
                    }
                },
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onEdit()
                },
            ),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(3f / 4f),
            ) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(coverFile)
                        .crossfade(true)
                        .build(),
                    contentDescription = video.desc,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            // 已处理且未打标的视频，封面略降透明度，突出已打标项
                            if (isProcessed && !isTagged) Modifier.alpha(0.72f) else Modifier
                        ),
                )

                // 播放按钮：居中半透明圆形按钮
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(36.dp)
                        .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClick = onPlay,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_play_arrow),
                        contentDescription = "播放",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }

                if (!isProcessed) {
                    Checkbox(
                        checked = isChecked,
                        onCheckedChange = null,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(32.dp),
                    )
                } else if (isTagged) {
                    // 已处理且确认打标：右上角显示精美圆底对号标记
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .size(22.dp)
                            .background(
                                color = MaterialTheme.colorScheme.primary,
                                shape = CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_check),
                            contentDescription = "已打标",
                            tint = Color.White,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }

                if (video.tagEditCount > 0) {
                    Text(
                        text = "已改${video.tagEditCount}次",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = MaterialTheme.colorScheme.onSecondary,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .background(
                                MaterialTheme.colorScheme.secondary.copy(alpha = 0.85f),
                                RoundedCornerShape(topEnd = 4.dp),
                            )
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }

            if (showCaption) {
                Text(
                    text = video.desc.ifBlank { video.userName },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isProcessed && !isTagged) {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.padding(4.dp),
                )
            }
        }
    }
}

private enum class CandidatePreviewFilter {
    ALL,
    INCLUDED,
    EXCLUDED,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CandidateVideosPreviewSheet(
    videos: List<DownloadedVideoEntity>,
    excludedIds: Set<String>,
    isAnalyzing: Boolean,
    onToggleExclusion: (String) -> Unit,
    onRestoreAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var filter by rememberSaveable { mutableStateOf(CandidatePreviewFilter.ALL) }
    val includedCount = videos.count { it.awemeId !in excludedIds }
    val excludedCount = excludedIds.size

    val displayedVideos = remember(videos, excludedIds, filter) {
        when (filter) {
            CandidatePreviewFilter.ALL -> videos
            CandidatePreviewFilter.INCLUDED -> videos.filter { it.awemeId !in excludedIds }
            CandidatePreviewFilter.EXCLUDED -> videos.filter { it.awemeId in excludedIds }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 24.dp),
        ) {
            // 顶栏：标题、统计与完成按钮
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.batch_tag_review_preview_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (excludedCount > 0) {
                            stringResource(
                                R.string.batch_tag_review_preview_summary_excluded,
                                videos.size,
                                includedCount,
                                excludedCount,
                            )
                        } else {
                            stringResource(
                                R.string.batch_tag_review_preview_summary,
                                videos.size,
                                includedCount,
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (excludedCount > 0 && !isAnalyzing) {
                        TextButton(onClick = onRestoreAll) {
                            Text(stringResource(R.string.batch_tag_review_preview_restore_all))
                        }
                    }
                    Button(onClick = onDismiss) {
                        Text(stringResource(R.string.batch_tag_review_preview_done))
                    }
                }
            }

            // 筛选标签行：全部 / 待分析 / 已排除
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = filter == CandidatePreviewFilter.ALL,
                    onClick = { filter = CandidatePreviewFilter.ALL },
                    label = { Text(stringResource(R.string.batch_tag_review_preview_filter_all, videos.size)) },
                )
                FilterChip(
                    selected = filter == CandidatePreviewFilter.INCLUDED,
                    onClick = { filter = CandidatePreviewFilter.INCLUDED },
                    label = { Text(stringResource(R.string.batch_tag_review_preview_filter_included, includedCount)) },
                )
                if (excludedCount > 0) {
                    FilterChip(
                        selected = filter == CandidatePreviewFilter.EXCLUDED,
                        onClick = { filter = CandidatePreviewFilter.EXCLUDED },
                        label = { Text(stringResource(R.string.batch_tag_review_preview_filter_excluded, excludedCount)) },
                    )
                }
            }

            if (isAnalyzing) {
                Text(
                    text = stringResource(R.string.batch_tag_review_preview_analyzing_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            // 封面网格："只显示封面即可，可以选择移除某些item，不参与llm分析"
            if (displayedVideos.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.batch_tag_review_no_videos_to_analyze),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 520.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(displayedVideos, key = { it.awemeId }) { video ->
                        val isExcluded = excludedIds.contains(video.awemeId)
                        CandidateCoverGridItem(
                            video = video,
                            isExcluded = isExcluded,
                            isAnalyzing = isAnalyzing,
                            onToggle = { onToggleExclusion(video.awemeId) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CandidateCoverGridItem(
    video: DownloadedVideoEntity,
    isExcluded: Boolean,
    isAnalyzing: Boolean,
    onToggle: () -> Unit,
) {
    val context = LocalContext.current
    val coverFile = remember(context, video.coverPath) { DownloadedMediaReadResolver(context).model(video.coverPath) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(3f / 4f)
            .clip(RoundedCornerShape(8.dp))
            .border(
                width = if (isExcluded) 1.dp else 1.5.dp,
                color = if (isExcluded) {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                } else {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                },
                shape = RoundedCornerShape(8.dp),
            )
            .clickable(enabled = !isAnalyzing) { onToggle() },
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context)
                .data(coverFile)
                .crossfade(true)
                .build(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .let { if (isExcluded) it.alpha(0.35f) else it },
        )

        if (isExcluded) {
            // 蒙层与已排除标记
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.35f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.batch_tag_review_preview_excluded_badge),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = Color.White,
                    modifier = Modifier
                        .background(
                            MaterialTheme.colorScheme.error.copy(alpha = 0.85f),
                            RoundedCornerShape(4.dp),
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }

            // 右上角恢复(+)图标
            if (!isAnalyzing) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(26.dp)
                        .background(
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.9f),
                            RoundedCornerShape(13.dp),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_add_white),
                        contentDescription = stringResource(R.string.batch_tag_review_preview_restore_all),
                        tint = Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        } else {
            // 右上角移除(X)图标
            if (!isAnalyzing) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(26.dp)
                        .background(
                            Color.Black.copy(alpha = 0.6f),
                            RoundedCornerShape(13.dp),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close_manage),
                        contentDescription = "移除",
                        tint = Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SingleVideoTagEditSheet(
    video: DownloadedVideoEntity,
    allTags: List<String>,
    currentTags: Set<String>,
    suggestedTags: Set<String>,
    near: Boolean,
    tagChanges: List<TagChangeSuggestion>,
    parentMap: Map<String, String>,
    tagCategories: Map<String, String>,
    thresholdTagIds: Map<String, Long>,
    initialAttribution: Long?,
    initialBelowNote: BatchThresholdBelowNote?,
    analysis: Long? = null,
    isBusy: Boolean,
    canDelete: Boolean,
    onDelete: () -> Unit,
    onSave: (String, List<String>, Long?, BatchThresholdBelowNote?, Boolean,AttributionEdit?) -> Unit,
    onDismiss: () -> Unit,
    onPlayVideo: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val cover = remember(context, video.coverPath) { DownloadedMediaReadResolver(context).model(video.coverPath) }
    val initialTags = remember(currentTags, suggestedTags, parentMap, allTags) {
        val initial = currentTags.ifEmpty { (if (near) suggestedTags - ThresholdComparison.MODIFIER else suggestedTags).flatMap { listOf(it) + TagHierarchy.ancestorsOf(it, parentMap) }.toSet() }
        initial.filter { it in allTags }
    }
    val checked = rememberCheckedTags(initialTags)
    val groups = remember(allTags, tagCategories, initialTags, suggestedTags) {
        val parents = tagCategories.values.toSet()
        val relevant = initialTags.toSet() + suggestedTags
        allTags.groupBy { tag -> tagCategories[tag] ?: tag.takeIf { it in parents } }
            .entries.sortedByDescending { group -> group.value.any { it in relevant } }
    }
    var showReasons by rememberSaveable(video.awemeId) { mutableStateOf(false) }
    val modifier = ThresholdComparison.MODIFIER
    val overall=rememberAttribution(video.awemeId,analysis)
    val aiAttribution = thresholdTagIds[tagChanges.firstNotNullOfOrNull { it.thresholdTag }]
    var chosenAttribution by rememberSaveable(video.awemeId) {
        mutableStateOf(initialAttribution)
    }
    var attributionEdited by rememberSaveable(video.awemeId) { mutableStateOf(false) }
    var belowReason by rememberSaveable(video.awemeId) { mutableStateOf(initialBelowNote?.reason) }
    var belowTagId by rememberSaveable(video.awemeId) { mutableStateOf(initialBelowNote?.tagId) }
    var belowEdited by rememberSaveable(video.awemeId) { mutableStateOf(false) }

    var editBelowReason by rememberSaveable(video.awemeId) { mutableStateOf(false) }
    val choices = thresholdTagIds.filterKeys { it in checked }
    val attribution = if (modifier in checked) {
        chosenAttribution?.takeIf { it in choices.values }
    } else null
    val belowNote = belowReason?.let { BatchThresholdBelowNote(belowTagId, it) }
    if (editBelowReason) {
        ThresholdBelowDialog(
            videoId = video.awemeId, choices = thresholdTagIds.filter { (name, id) -> name in checked || id == aiAttribution },
            note = belowNote, suggestedTagId = aiAttribution,
            onSave = { edited ->
                belowReason = edited?.reason
                belowTagId = edited?.tagId
                belowEdited = true
                editBelowReason = false
            },
            onDismiss = { editBelowReason = false },
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier.size(width = 44.dp, height = 58.dp).clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onPlayVideo),
                ) {
                    AsyncImage(
                        model = cover, contentDescription = null, contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Box(
                        modifier = Modifier.align(Alignment.Center).size(24.dp)
                            .background(Color.Black.copy(alpha = 0.55f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_play_arrow),
                            contentDescription = stringResource(R.string.batch_review_play_video),
                            tint = Color.White,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        video.desc.trim().ifBlank { video.userName.ifBlank { video.awemeId } },
                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (video.userName.isNotBlank()) Text(
                        "@${video.userName}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    stringResource(R.string.batch_review_quick_tag_count, checked.size),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                )
            }

            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("review_quick_tags"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (analysis != null) item(key="borderline") {
                    ThresholdReviewPanel(analysis) { row,positive ->
                        if(CompositeScope.isGroup(row.tagId)) {
                            overall.review(positive,checked)
                            if(positive) { chosenAttribution=null;belowReason=null;belowEdited=true }
                            return@ThresholdReviewPanel
                        }
                        overall.edit=null
                        checked.add(row.name)
                        attributionEdited=true
                        belowEdited=true
                        belowReason=null
                        belowTagId=null
                        if (positive) {
                            checked.add(modifier)
                            chosenAttribution=row.tagId
                        } else {
                            checked.remove(modifier)
                            chosenAttribution=null
                            belowReason=com.blitz.downloader.model.ThresholdBasis.OVERALL_VALUE
                            belowTagId=row.tagId
                        }
                    }
                }
                if (tagChanges.isNotEmpty()) item(key = "reasons") {
                    Column {
                        TextButton(onClick = { showReasons = !showReasons }) {
                            Text(stringResource(if (showReasons) R.string.batch_review_hide_reason else R.string.batch_review_view_reason))
                        }
                        if (showReasons) {
                            tagChanges.forEach { change ->
                                Text(change.description(), style = MaterialTheme.typography.bodySmall)
                                if (change.action == "replace") TextButton(
                                    onClick = {
                                        val additions = setOf(change.tagName) + TagHierarchy.ancestorsOf(change.tagName, parentMap)
                                        val next = TagChangeSuggestions.apply(checked.toSet(), additions, listOf(change))
                                        checked.clear()
                                        checked.addAll(next.filter { it in allTags })
                                    },
                                    enabled = !isBusy,
                                ) { Text(stringResource(R.string.ai_apply_replacement)) }
                            }
                        }
                    }
                }
                items(groups, key = { "group:${it.key.orEmpty()}" }) { (group, tags) ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            group ?: stringResource(R.string.batch_review_other_tags),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            tags.forEach { tag ->
                                val selected = tag in checked
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        if (tag == modifier) {
                                            chosenAttribution = null
                                            attributionEdited = false
                                        }
                                        if (selected) checked.remove(tag)
                                        else {
                                            val additions = listOf(tag) + TagHierarchy.ancestorsOf(tag, parentMap)
                                            checked.addAll(additions.filter { it in allTags && it !in checked })
                                        }
                                    },
                                    enabled = !isBusy,
                                    label = { Text(tag, style = MaterialTheme.typography.labelMedium) },
                                    modifier = Modifier.testTag("review_quick_tag_$tag"),
                                )
                            }
                        }
                        if (modifier in tags) {
                            if (modifier in checked && choices.isNotEmpty()) {
                                AttributionButton(overall,checked,attribution) {
                                    chosenAttribution=it
                                    attributionEdited=true
                                }
                            } else if (modifier !in checked && (modifier in suggestedTags || belowNote!=null)) {
                                if (belowNote!=null) Text("已标略低 · 保存后生效",style=MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { editBelowReason = true }, enabled = !isBusy,
                                    contentPadding = PaddingValues(horizontal = 4.dp)) {
                                    Text(editBelowReasonLabel(belowNote), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDelete, enabled = canDelete && !isBusy, modifier = Modifier.testTag("review_delete_video")) {
                    Text(stringResource(R.string.batch_review_delete_video), color = if (canDelete && !isBusy)
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
                Button(
                    onClick = {
                        val edit=overall.selection(checked,attribution)
                        onSave(video.awemeId, allTags.filter { it in checked }, if(attributionEdited) edit?.value?.single ?: attribution else initialAttribution?.takeIf { it==attribution },
                            belowNote?.takeIf { modifier !in checked }, belowEdited,edit)
                    },
                    enabled = !isBusy,
                ) { Text(stringResource(R.string.batch_review_save_video_tags)) }
            }
        }
    }
}
