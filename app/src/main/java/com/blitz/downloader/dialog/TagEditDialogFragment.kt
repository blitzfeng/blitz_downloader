package com.blitz.downloader.dialog

import com.blitz.downloader.model.AttributionEdit
import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.model.CompositeScope

import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import com.blitz.downloader.R
import com.blitz.downloader.activity.VideoPlayerActivity
import com.blitz.downloader.activity.openDiagnostic
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitz.downloader.viewmodel.TagEditDialogViewModel
import com.blitz.downloader.llm.TagChangeSuggestions

/**
 * 单条记录的「设置标签」弹窗（Compose / Material 3），窗口层面的处理见 [ComposeDialogFragment]。
 *
 * 语义是**整体覆盖**（不是追加）：确认时把勾选结果原样写回，取消勾选即删标签。所以
 * **「确定」不做非空校验**——清空全部标签是有效操作，这点与 [BatchTagDialogFragment] 相反。
 *
 * 当前已打的标签由 [ARG_CURRENT_TAGS] 传入做预勾选；勾选状态用 `rememberSaveable` 保存，转屏不丢。
 * 结果走 `FragmentResult`（[REQUEST_KEY]），记录 id 原样回传，宿主不必自己缓存。
 *
 * **「AI 建议」入口**（`ai-tag-suggestions`）：功能开关关闭时不展示（`AppSettings` 属于运行时偏好，
 * 不算"网络与数据库操作"，弹窗直接读取，不必经过 ViewModel）；点击后调用 [TagEditDialogViewModel]
 * （网络+数据库操作走 ViewModel，是本弹窗唯一持有的一个）发起请求，返回结果与当前已勾选集合
 * 普通建议并入勾选集合，替换建议由用户点击应用后才移除对应旧标签；最终确定才写库。
 */
class TagEditDialogFragment : ComposeDialogFragment() {

    private val viewModel: TagEditDialogViewModel by viewModels()

    private val awemeId: String
        get() = requireArguments().getString(ARG_AWEME_ID).orEmpty()

    private val secUserId: String
        get() = requireArguments().getString(ARG_SEC_USER_ID).orEmpty()

    private val desc: String
        get() = requireArguments().getString(ARG_DESC).orEmpty()

    private val coverPath: String
        get() = requireArguments().getString(ARG_COVER_PATH).orEmpty()

    private val videoFilePath: String
        get() = requireArguments().getString(ARG_VIDEO_FILE_PATH).orEmpty()

    private val allTags: List<String>
        get() = requireArguments().getStringArrayList(ARG_ALL_TAGS).orEmpty()

    private val currentTags: List<String>
        get() = requireArguments().getStringArrayList(ARG_CURRENT_TAGS).orEmpty()

    /** 标签名 → 上级标签名，只含有上级的条目；见 [com.blitz.downloader.data.VideoTagRepository.getParentMap]。 */
    private val parentMap: Map<String, String>
        get() {
            val keys = requireArguments().getStringArrayList(ARG_PARENT_MAP_KEYS).orEmpty()
            val values = requireArguments().getStringArrayList(ARG_PARENT_MAP_VALUES).orEmpty()
            return keys.zip(values).toMap()
        }

    @Composable
    override fun DialogContent() {
        val aiState by viewModel.aiState.collectAsState()
        val result=remember { mutableStateOf<AttributionEdit?>(null) }
        TagEditDialogContent(
            videoId=awemeId,
            attributionResult={ result.value=it },
            allTags = allTags,
            currentTags = currentTags,
            parentMap = parentMap,
            aiSuggestionEnabled = AppSettings.isAiSuggestionEnabled(requireContext()),
            aiState = aiState,
            hasVideoFile = videoFilePath.isNotBlank(),
            onRequestAiSuggestion = { selected ->
                viewModel.requestSuggestion(awemeId, secUserId, desc, coverPath, videoFilePath, selected)
            },
            onShowLogs = {
                if (childFragmentManager.findFragmentByTag("AiVideoLogs") == null) {
                    AiVideoLogDialogFragment.newInstance(awemeId).show(childFragmentManager, "AiVideoLogs")
                }
            },
            onPreviewVideo = { startActivity(VideoPlayerActivity.createFileIntent(requireContext(), videoFilePath)) },
            onConfirm = { tags, aiAnalysisId, evaluated, replacements, below, positiveTag ->
                finishWith(tags, aiAnalysisId, evaluated, replacements, below, positiveTag,result.value)
            },
            onCancel = { dismiss() },
        )
    }

    private fun finishWith(
        tags: List<String>, aiAnalysisId: Long?, evaluated: List<String>, replacements: List<String>,
        below: List<String>, positiveTag: String?, result:AttributionEdit?,
    ) {
        parentFragmentManager.setFragmentResult(
            REQUEST_KEY,
            Bundle().apply {
                putString(RESULT_AWEME_ID, awemeId)
                putStringArrayList(RESULT_TAGS, ArrayList(tags))
                putStringArrayList(RESULT_EVALUATED, ArrayList(evaluated))
                putStringArrayList(RESULT_REPLACEMENTS, ArrayList(replacements))
                putStringArrayList(RESULT_THRESHOLD_BELOW_TAGS, ArrayList(below))
                putString(RESULT_THRESHOLD_POSITIVE_TAG, positiveTag)
                result?.let { putString(RESULT_ATTR,PreferenceJson.encode(it)) }
                // 只在本次编辑用过「AI 建议」时携带，未使用时不带这个 key（与既有行为等价）
                if (aiAnalysisId != null) putLong(RESULT_AI_ANALYSIS_ID, aiAnalysisId)
            },
        )
        dismiss()
    }

    companion object {
        const val REQUEST_KEY = "TagEditDialogFragment"

        const val RESULT_AWEME_ID = "awemeId"

        /** 勾选结果，**整体覆盖**该记录的标签（空列表 = 清空）。 */
        const val RESULT_TAGS = "tags"
        const val RESULT_EVALUATED = "evaluated"
        const val RESULT_REPLACEMENTS = "replacements"

        /** 本次编辑用过「AI 建议」时携带，关联的 `VideoAiAnalysisEntity.id`，供宿主写入反馈样例。 */
        const val RESULT_AI_ANALYSIS_ID = "aiAnalysisId"
        const val RESULT_THRESHOLD_BELOW_TAGS = "thresholdBelowTags"
        const val RESULT_THRESHOLD_POSITIVE_TAG = "thresholdPositiveTag"

        private const val ARG_AWEME_ID = "arg_aweme_id"
        private const val ARG_SEC_USER_ID = "arg_sec_user_id"
        private const val ARG_DESC = "arg_desc"
        private const val ARG_COVER_PATH = "arg_cover_path"
        private const val ARG_VIDEO_FILE_PATH = "arg_video_file_path"
        private const val ARG_ALL_TAGS = "arg_all_tags"
        private const val ARG_CURRENT_TAGS = "arg_current_tags"
        private const val ARG_PARENT_MAP_KEYS = "arg_parent_map_keys"
        private const val ARG_PARENT_MAP_VALUES = "arg_parent_map_values"
        private const val TAG = "TagEditDialogFragment"

        /**
         * 在 [host] 的 childFragmentManager 上弹出。
         * 宿主监听结果用 `childFragmentManager.setFragmentResultListener(REQUEST_KEY, ...)`。
         * [parentMap]（标签名 → 上级标签名）默认空，缺省时勾选界面不会有"选中带默认值"的联动。
         *
         * [secUserId]/[desc]/[coverPath]/[videoFilePath] 是「AI 建议」需要的上下文，功能关闭时
         * 弹窗不会用到这几个值，调用方仍需按需传入（AI 功能随时可能被用户开启）。
         */
        fun show(
            host: Fragment,
            awemeId: String,
            allTags: List<String>,
            currentTags: Collection<String>,
            parentMap: Map<String, String> = emptyMap(),
            secUserId: String = "",
            desc: String = "",
            coverPath: String = "",
            videoFilePath: String = "",
        ) {
            TagEditDialogFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_AWEME_ID, awemeId)
                    putString(ARG_SEC_USER_ID, secUserId)
                    putString(ARG_DESC, desc)
                    putString(ARG_COVER_PATH, coverPath)
                    putString(ARG_VIDEO_FILE_PATH, videoFilePath)
                    putStringArrayList(ARG_ALL_TAGS, ArrayList(allTags))
                    putStringArrayList(ARG_CURRENT_TAGS, ArrayList(currentTags))
                    putStringArrayList(ARG_PARENT_MAP_KEYS, ArrayList(parentMap.keys))
                    putStringArrayList(ARG_PARENT_MAP_VALUES, ArrayList(parentMap.values))
                }
            }.show(host.childFragmentManager, TAG)
        }
    }
}

@Composable
private fun TagAction(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.defaultMinSize(minWidth = 48.dp),
        contentPadding = PaddingValues(horizontal = 4.dp),
    ) { Text(text) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TagEditDialogContent(
    allTags: List<String>,
    currentTags: List<String>,
    parentMap: Map<String, String>,
    aiSuggestionEnabled: Boolean,
    aiState: TagEditDialogViewModel.AiSuggestionState,
    hasVideoFile: Boolean,
    onRequestAiSuggestion: (Set<String>) -> Unit,
    onPreviewVideo: () -> Unit,
    onConfirm: (List<String>, Long?, List<String>, List<String>, List<String>, String?) -> Unit,
    onCancel: () -> Unit,
    onShowLogs: () -> Unit = {},
    videoId:String="", attributionResult:(AttributionEdit?)->Unit={},
) {
    val reviewContext = androidx.compose.ui.platform.LocalContext.current
    val checked = rememberCheckedTags(currentTags)
    var usedAiAnalysisId by rememberSaveable { mutableStateOf<Long?>(null) }
    var suggested by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var touched by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var appliedReplacements by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var thresholdBelowTags by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var thresholdPositiveTag by rememberSaveable { mutableStateOf<String?>(null) }
    val success = aiState as? TagEditDialogViewModel.AiSuggestionState.Success
    val attribution=rememberAttribution(videoId,success?.analysisId)
    val scoped = success?.tagChanges?.firstOrNull { it.thresholdTag != null }
    val examined = success?.examinedThresholdTags.orEmpty().ifEmpty { listOfNotNull(scoped?.thresholdTag) }
    val modifier = "夯"

    // 替换项等待显式应用；同一次分析只预勾选一次，避免转屏后覆盖用户的后续调整。
    LaunchedEffect(aiState) {
        if (aiState is TagEditDialogViewModel.AiSuggestionState.Success && usedAiAnalysisId != aiState.analysisId) {
            val automaticallySelected = modifier !in checked ||
                (modifier in suggested && modifier !in touched && attribution.edit == null)
            val replacements = aiState.tagChanges.filter { it.action == "replace" }.map { it.tagName }.toSet()
            // 临界建议等待用户表态。未触碰的夯不计入取消，即使上一轮曾自动勾选。
            if (aiState.needsThresholdReview && automaticallySelected && modifier !in currentTags) checked.remove(modifier)
            suggested = ArrayList(aiState.suggestedTagNames.filter {
                it in allTags && it !in replacements && !(it==modifier && aiState.needsThresholdReview)
            })
            appliedReplacements = arrayListOf()
            thresholdBelowTags = arrayListOf()
            if (automaticallySelected) thresholdPositiveTag = null
            checked.addAll(suggested)
            usedAiAnalysisId = aiState.analysisId
        }
    }

    DialogHeadline(stringResource(R.string.manage_edit_tags_title))
    val hasActions = aiSuggestionEnabled || hasVideoFile || success != null
    Spacer(Modifier.height(if (hasActions) 6.dp else 16.dp))
    if (hasActions) {
        // 操作栏 20dp 加按钮内边距 4dp，与弹窗标题和正文的起点一致。
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (aiSuggestionEnabled) {
                TagAction(stringResource(R.string.tag_edit_ai_suggest_button),
                    enabled = aiState !is TagEditDialogViewModel.AiSuggestionState.Loading
                ) { onRequestAiSuggestion(checked.toSet()) }
                TagAction(stringResource(R.string.tag_edit_ai_logs), onClick = onShowLogs)
                if (aiState is TagEditDialogViewModel.AiSuggestionState.Loading) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterVertically).size(20.dp))
                }
            }
            // 判断 AI 建议/手动打标是否准确经常需要回看画面，与 AI 建议开关无关，独立展示
            if (hasVideoFile) {
                TagAction(stringResource(R.string.tag_edit_preview_video_button), onClick = onPreviewVideo)
            }
            if (success != null) {
                TagAction(stringResource(R.string.ai_diagnostic_title)) {
                    openDiagnostic(reviewContext, success.analysisId)
                }
            }
        }
        if (aiSuggestionEnabled && aiState is TagEditDialogViewModel.AiSuggestionState.Failed) {
            Text(
                text = stringResource(R.string.tag_edit_ai_suggest_failed, aiState.message),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }
        Spacer(Modifier.height(4.dp))
    }
    if (aiState is TagEditDialogViewModel.AiSuggestionState.Success) {
        com.blitz.downloader.activity.ThresholdReviewPanel(aiState.analysisId) { row,positive ->
            if(CompositeScope.isGroup(row.tagId)) {
                attribution.review(positive,checked)
                if(positive) { thresholdPositiveTag=null; thresholdBelowTags=arrayListOf() }
                return@ThresholdReviewPanel
            }
            attribution.edit=null
            checked.add(row.name)
            if (positive) {
                checked.add(modifier)
                thresholdPositiveTag=row.name
                thresholdBelowTags=arrayListOf()
            } else {
                checked.remove(modifier)
                thresholdPositiveTag=null
                thresholdBelowTags=ArrayList((thresholdBelowTags+row.name).distinct())
            }
        }
        aiState.tagChanges.forEach { change ->
            Text(
                change.description(),
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            if (change.action == "replace") {
                TextButton(onClick = {
                    val next = TagChangeSuggestions.apply(checked.toSet(), setOf(change.tagName), listOf(change))
                    checked.clear()
                    checked.addAll(next)
                    appliedReplacements = ArrayList((appliedReplacements + change.tagName).distinct())
                }, modifier = Modifier.padding(horizontal = 24.dp)) {
                    Text(stringResource(R.string.ai_apply_replacement))
                }
            }
        }
    }
    val feedbackTags = examined.filter { it in checked }
    val canMarkBelow = modifier in allTags && modifier !in currentTags
    val canAttribute = modifier in checked
    if (feedbackTags.isNotEmpty() && (canMarkBelow || canAttribute)) {
        ThresholdFeedback(
            tags = feedbackTags,
            belowTags = thresholdBelowTags,
            positiveTag = thresholdPositiveTag,
            canMarkBelow = canMarkBelow,
            canAttribute = canAttribute,
            onBelow = { tag ->
                val below = tag in thresholdBelowTags
                thresholdBelowTags = ArrayList(if (below) thresholdBelowTags - tag else thresholdBelowTags + tag)
                if (!below) {
                    checked.remove(modifier)
                    thresholdPositiveTag = null
                }
            },
            onAttribute = { tag ->
                thresholdPositiveTag = if (thresholdPositiveTag == tag) null else tag
                attribution.choose(attribution.names.entries.find { it.value==thresholdPositiveTag }?.let {
                    com.blitz.downloader.model.Attribution.single(it.key)
                } ?: com.blitz.downloader.model.Attribution())
            },
        )
    }
    if(canAttribute && videoId.isNotBlank()) AttributionButton(attribution,checked,
        attribution.names.entries.find { it.value==thresholdPositiveTag }?.key) { id ->
        thresholdPositiveTag=attribution.names[id]
    }
    TagCheckGrid(
        allTags = allTags,
        checked = checked,
        onToggle = { tag ->
            usedAiAnalysisId?.let { com.blitz.downloader.data.ThresholdReviewQueue.stop(reviewContext,it) }
            touched = ArrayList((touched + tag).distinct())
            if (tag in checked) {
                checked.remove(tag) // 取消：只影响这一个标签，不联动
                if (tag in thresholdBelowTags) thresholdBelowTags = ArrayList(thresholdBelowTags - tag)
            } else {
                checked.add(tag)
                if (tag == modifier) thresholdBelowTags = arrayListOf()
                val parent = parentMap[tag]
                if (!parent.isNullOrBlank()) checked.add(parent) // 选中：顺手带上父标签默认值
            }
            if (tag == modifier || tag == thresholdPositiveTag) thresholdPositiveTag = null
        },
    )
    Spacer(Modifier.height(16.dp))
    DialogActions(
        trailing = {
            TextButton(onClick = { usedAiAnalysisId?.let { com.blitz.downloader.data.ThresholdReviewQueue.stop(reviewContext,it) }; onCancel() }) { Text(stringResource(android.R.string.cancel)) }
            // 覆盖语义：一个都不勾也要能确认（= 清空该记录的标签），所以不做 enabled 判断
            TextButton(onClick = {
                val accepted = allTags.filter { it in checked }
                attributionResult(attribution.selection(accepted,attribution.names.entries.find { it.value==thresholdPositiveTag }?.key))
                onConfirm(accepted, usedAiAnalysisId,
                    (suggested + touched + appliedReplacements).distinct(), appliedReplacements,
                    thresholdBelowTags.filter { modifier !in accepted && it in accepted },
                    thresholdPositiveTag?.takeIf { modifier in accepted && it in accepted })
            }) {
                Text(stringResource(android.R.string.ok))
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThresholdFeedback(
    tags: List<String>,
    belowTags: List<String>,
    positiveTag: String?,
    canMarkBelow: Boolean,
    canAttribute: Boolean,
    onBelow: (String) -> Unit,
    onAttribute: (String) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)
            .heightIn(max = 152.dp).verticalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (tag in tags) {
            val pair = "$tag × 夯"
            val belowLabel = if (tag in belowTags) "撤回略低" else "标为略低"
            val attributeLabel = if (positiveTag == tag) "取消归因" else "归因"
            if (canMarkBelow && canAttribute) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(pair, style = MaterialTheme.typography.bodySmall, modifier = Modifier.align(Alignment.CenterVertically))
                    ThresholdFeedbackButton(belowLabel, "$belowLabel · $pair") { onBelow(tag) }
                    ThresholdFeedbackButton(attributeLabel, "$attributeLabel · $pair") { onAttribute(tag) }
                }
            } else if (canMarkBelow) {
                ThresholdFeedbackButton("$pair · $belowLabel", "$belowLabel · $pair") { onBelow(tag) }
            } else {
                ThresholdFeedbackButton("$pair · $attributeLabel", "$attributeLabel · $pair") { onAttribute(tag) }
            }
        }
    }
}

@Composable
private fun ThresholdFeedbackButton(label: String, description: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = description },
        contentPadding = PaddingValues(horizontal = 8.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

@Preview(showBackground = true)
@Composable
private fun TagEditDialogPreview() {
    BlitzTheme {
        DialogContainer {
            TagEditDialogContent(
                allTags = listOf("美腿", "可爱", "纯欲", "波霸", "乳沟", "穿搭"),
                currentTags = listOf("可爱", "穿搭"),
                parentMap = emptyMap(),
                aiSuggestionEnabled = true,
                aiState = TagEditDialogViewModel.AiSuggestionState.Idle,
                hasVideoFile = true,
                onRequestAiSuggestion = {},
                onPreviewVideo = {},
                onConfirm = { _, _, _, _, _, _ -> },
                onCancel = {},
            )
        }
    }
}
