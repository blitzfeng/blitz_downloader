package com.blitz.downloader.activity

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import coil.compose.AsyncImage
import com.blitz.downloader.R
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.BatchReviewSelection
import com.blitz.downloader.data.ThresholdReviewState
import com.blitz.downloader.data.ThresholdVideo
import com.blitz.downloader.data.db.TagThresholdExamples
import com.blitz.downloader.model.ThresholdComparison
import com.blitz.downloader.model.ThresholdFinding
import com.blitz.downloader.model.ThresholdReference
import com.blitz.downloader.model.ThresholdSupplements
import com.blitz.downloader.model.ThresholdVerdict
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitz.downloader.viewmodel.TagThresholdState
import com.blitz.downloader.viewmodel.TagThresholdViewModel
import java.text.DateFormat
import java.util.Date

class TagThresholdActivity : AppCompatActivity() {
    private val viewModel by viewModels<TagThresholdViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.enableEdgeToEdge(window)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        setContent { BlitzTheme { Screen() } }
        viewModel.load(intent.getStringExtra(BatchReviewSelection.EXTRA))
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Screen() {
        val state by viewModel.state.collectAsState()
        var commonRulesDraft by rememberSaveable { mutableStateOf<String?>(null) }
        var editor by rememberSaveable { mutableStateOf(false) }
        var picking by rememberSaveable { mutableStateOf<String?>(null) }
        val revisionAtOpen = remember(editor) { state.savedExamplesCount }
        LaunchedEffect(state.savedExamplesCount) {
            if (state.savedExamplesCount > revisionAtOpen) editor = false
        }
        LaunchedEffect(editor, state.tag?.id, state.busy, state.choices) {
            if (editor && state.tag != null && !state.busy && state.choices == null && state.message == null) {
                viewModel.loadChoices()
            }
        }
        val comparing = state.busy && state.openId != null && state.opened?.complete != true
        DisposableEffect(comparing) {
            if (comparing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onDispose { if (comparing) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        val back = {
            when {
                commonRulesDraft != null -> commonRulesDraft = null
                picking != null -> picking = null
                editor -> editor = false
                state.openId != null && !state.busy -> viewModel.closeReview()
                else -> finish()
            }
        }
        BackHandler(enabled = commonRulesDraft != null || editor || state.openId != null) { back() }
        val title = when {
            commonRulesDraft != null -> "通用门槛规则"
            picking != null -> "选择样例视频"
            editor -> "编辑门槛样例"
            state.openId != null -> "同类优选"
            else -> getString(R.string.tag_threshold_examples)
        }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(title) },
                    navigationIcon = {
                        IconButton(onClick = back) {
                            Icon(painterResource(R.drawable.ic_back_arrow), contentDescription = "返回")
                        }
                    },
                )
            },
            bottomBar = {
                val review = state.opened
                if (review != null && review.complete && review.approved == null && !review.row.tagDeleted) {
                    Surface(tonalElevation = 2.dp) {
                        Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Button(
                                onClick = { viewModel.confirm(review.row.id) },
                                modifier = Modifier.fillMaxWidth(), enabled = !state.busy,
                            ) {
                                Text(if (review.selected.isEmpty() && review.below.isNotEmpty()) "保存 ${review.below.size} 条略低判断"
                                else if (review.selected.isEmpty()) "完成审核（未勾选）"
                                else "确认给所选 ${review.selected.size} 条加「夯」")
                            }
                        }
                    }
                }
            },
        ) { insets ->
            Column(Modifier.padding(insets).consumeWindowInsets(insets).fillMaxSize().imePadding()) {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.message?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
                val opened = state.opened
                val commonRules = commonRulesDraft
                when {
                    commonRules != null -> CommonRulesEditor(commonRules, { commonRulesDraft = it }) {
                        viewModel.saveCommonRules(commonRules)
                        commonRulesDraft = null
                    }
                    editor && state.tag != null -> Editor(state, picking) { picking = it }
                    opened != null -> Review(state, opened)
                    state.openId == null -> Overview(
                        state, editCommonRules = { commonRulesDraft = state.commonRules.orEmpty() },
                        edit = {
                            editor = true
                            viewModel.loadChoices()
                        },
                    )
                }
            }
        }
    }

    @Composable
    private fun Overview(state: TagThresholdState, editCommonRules: () -> Unit, edit: () -> Unit) {
        var selectingTag by remember { mutableStateOf(false) }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card(onClick = editCommonRules, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("通用门槛规则", style = MaterialTheme.typography.titleMedium)
                        Text(
                            state.commonRules ?: "为所有「夯」判断设置共用条件",
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
            item {
                if (state.tags.isEmpty() && !state.busy) Text("暂无可用于 AI 优选的普通标签")
                if (state.tags.isNotEmpty()) Box {
                    OutlinedButton(onClick = { selectingTag = true }, enabled = !state.busy) {
                        Text("普通标签 · ${state.tag?.tagName.orEmpty()}")
                    }
                    DropdownMenu(expanded = selectingTag, onDismissRequest = { selectingTag = false }) {
                        state.tags.forEach { tag ->
                            DropdownMenuItem(text = { Text(tag.tagName) }, onClick = {
                                selectingTag = false
                                viewModel.chooseTag(tag)
                            })
                        }
                    }
                }
            }
            state.tag?.let {
                val pair = state.examples
                item {
                    ExampleCard(ThresholdComparison.UPPER_LABEL, pair?.upperVideoId, pair?.upperReason, state.examplesMedia)
                }
                item {
                    ExampleCard(ThresholdComparison.LOWER_LABEL, pair?.lowerVideoId, pair?.lowerReason, state.examplesMedia)
                }
                items(state.supplements.byCode().entries.toList(), key = { it.value.videoId }) { (code, sample) ->
                    ExampleCard(ThresholdComparison.imageLabel(code), sample.videoId, sample.reason, state.examplesMedia)
                }
                items(state.excellent, key = { it.videoId }) { sample ->
                    ExampleCard("优秀案例 · 学习正例", sample.videoId, sample.reason, state.examplesMedia)
                }
                item { OutlinedButton(onClick = edit, enabled = !state.busy) { Text("编辑样例") } }
            }
            if (state.fromSelection) item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.preparation?.let { prep ->
                        Text("符合条件 ${prep.eligible.size} 条")
                        val excluded = listOf(
                            prep.missing to "视频不可读",
                            prep.mismatched to "标签不匹配",
                            prep.alreadyMarked to "已有「夯」",
                            prep.references to "门槛样例",
                        ).filter { it.first > 0 }
                        if (excluded.isNotEmpty()) Text(excluded.joinToString(" · ") { "${it.second} ${it.first} 条" })
                        if (!prep.hasExamples) Text("请先保存两条可播放的门槛样例")
                        if (prep.eligible.size > ThresholdComparison.MAX_CANDIDATES) Text("每轮最多比较 16 条，请缩小选择范围")
                        val model = state.model
                        if (model == null) Text("请先在设置中配置 OpenAI 图片分析模型")
                        else Text("OpenAI · $model", style = MaterialTheme.typography.bodySmall)
                        Button(
                            onClick = viewModel::create,
                            enabled = !state.busy && prep.hasExamples && model != null &&
                                prep.eligible.size in 1..ThresholdComparison.MAX_CANDIDATES,
                        ) { Text("开始同类优选") }
                    }
                }
            }
            if (state.reviews.isNotEmpty()) item { Text("优选记录", style = MaterialTheme.typography.titleMedium) }
            items(state.reviews, key = { it.row.id }) { review ->
                Card(onClick = { viewModel.open(review.row.id) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("${review.row.tagName} · ${review.input.candidates.size} 条")
                        val whenCreated = remember(review.row.createdAtMillis) {
                            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(review.row.createdAtMillis))
                        }
                        val status = when {
                            review.approved != null -> "已审核"
                            review.complete -> "待确认"
                            else -> "比较 ${review.succeeded}/${review.groups.size}"
                        }
                        Text("$status · $whenCreated", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }

    @Composable
    private fun CommonRulesEditor(text: String, onChange: (String) -> Unit, save: () -> Unit) {
        val limit = AppSettings.MAX_COMMON_THRESHOLD_RULES_LENGTH
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Text("用于普通 AI 分析和同类优选判断是否达到「夯」。每行写一条，清空后保存可移除规则。") }
            item {
                OutlinedTextField(
                    value = text,
                    onValueChange = onChange,
                    label = { Text("规则内容") },
                    supportingText = { Text("${text.length} / $limit") },
                    isError = text.length > limit,
                    minLines = 4,
                    maxLines = 7,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item { Button(onClick = save, enabled = text.length <= limit) { Text("保存规则") } }
        }
    }

    @Composable
    private fun ExampleCard(title: String, id: String?, reason: String?, media: Map<String, ThresholdVideo>) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (id == null) Text("尚未设置")
                else {
                    val video = media[id]
                    VideoPreview(video, "样例视频已失效")
                    Text(ThresholdComparison.describeReferences(reason.orEmpty()))
                }
            }
        }
    }

    private enum class OptionalGroup(val title: String, val needsModifier: Boolean?, val limit: Int) {
        UPPER("补充刚达标样例", true, ThresholdComparison.MAX_SUPPLEMENTS_PER_SIDE),
        LOWER("补充略低样例", false, ThresholdComparison.MAX_SUPPLEMENTS_PER_SIDE),
        EXCELLENT("优秀案例", null, 2),
    }

    @Composable
    private fun Editor(state: TagThresholdState, picking: String?, choose: (String?) -> Unit) {
        val tag = checkNotNull(state.tag)
        var upperId by rememberSaveable(tag.id) { mutableStateOf(state.examples?.upperVideoId) }
        var lowerId by rememberSaveable(tag.id) { mutableStateOf(state.examples?.lowerVideoId) }
        var upperReason by rememberSaveable(tag.id) { mutableStateOf(state.examples?.upperReason.orEmpty()) }
        var lowerReason by rememberSaveable(tag.id) { mutableStateOf(state.examples?.lowerReason.orEmpty()) }
        val slots = remember { OptionalGroup.entries.flatMap { group -> List(group.limit) { group } } }
        fun samples(group: OptionalGroup) = when (group) {
            OptionalGroup.UPPER -> state.supplements.upper
            OptionalGroup.LOWER -> state.supplements.lower
            OptionalGroup.EXCELLENT -> state.excellent
        }
        val initial = OptionalGroup.entries.flatMap { group -> List(group.limit) { samples(group).getOrNull(it) } }
        var optionalIds by rememberSaveable(tag.id) { mutableStateOf(ArrayList(initial.map { it?.videoId.orEmpty() })) }
        var optionalReasons by rememberSaveable(tag.id) { mutableStateOf(ArrayList(initial.map { it?.reason.orEmpty() })) }
        if (picking != null) {
            val slot = picking.toIntOrNull()
            val reserved = buildList {
                if (picking != ThresholdComparison.UPPER) upperId?.let(::add)
                if (picking != ThresholdComparison.LOWER) lowerId?.let(::add)
                addAll(optionalIds.filterIndexed { i, id -> i != slot && id.isNotBlank() })
            }.toSet()
            val needsModifier = when (picking) {
                ThresholdComparison.UPPER -> true
                ThresholdComparison.LOWER -> false
                else -> slot?.let { slots.getOrNull(it)?.needsModifier }
            }
            val eligible = state.choices.orEmpty().filter { needsModifier == null || it.hasModifier == needsModifier }
            val filterLabel = when (needsModifier) {
                true -> "已标记「${tag.tagName}」和「夯」"
                false -> "已标记「${tag.tagName}」，尚未标记「夯」"
                null -> "已标记「${tag.tagName}」"
            }
            Picker(eligible, reserved, filterLabel, state.busy) { video ->
                when (picking) {
                    ThresholdComparison.UPPER -> upperId = video.id
                    ThresholdComparison.LOWER -> lowerId = video.id
                    else -> optionalIds = ArrayList(optionalIds).apply { set(checkNotNull(slot), video.id) }
                }
                choose(null)
            }
            return
        }
        fun selected(group: OptionalGroup) = slots.indices.filter { slots[it] == group && optionalIds[it].isNotBlank() }
            .map { ThresholdReference(optionalIds[it], optionalReasons[it]) }
        val media = remember(state.choices, state.examplesMedia) { state.examplesMedia + state.choices.orEmpty().associateBy { it.id } }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Text("「${tag.tagName}」", style = MaterialTheme.typography.titleMedium) }
            item {
                ReferenceEditor(ThresholdComparison.UPPER_LABEL, "写明这条视频为什么刚达到门槛。",
                    media[upperId], upperReason, { upperReason = it }, state.busy) {
                    choose(ThresholdComparison.UPPER)
                }
            }
            item {
                ReferenceEditor(ThresholdComparison.LOWER_LABEL, "写明与刚达标样例的主要差距，以及有哪些加分。",
                    media[lowerId], lowerReason, { lowerReason = it }, state.busy) {
                    choose(ThresholdComparison.LOWER)
                }
            }
            items(OptionalGroup.entries) { group ->
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${group.title}（可选，最多 ${group.limit} 条）", style = MaterialTheme.typography.titleMedium)
                    val members = slots.indices.filter { slots[it] == group }
                    val nextEmpty = members.firstOrNull { optionalIds[it].isBlank() }
                    for (slot in members.filter { optionalIds[it].isNotBlank() }) {
                        VideoPreview(media[optionalIds[slot]], "样例视频已失效")
                        Row {
                            OutlinedButton(onClick = { choose(slot.toString()) }, enabled = !state.busy) { Text("更换视频") }
                            TextButton(onClick = {
                                optionalIds = ArrayList(optionalIds).apply { set(slot, "") }
                                optionalReasons = ArrayList(optionalReasons).apply { set(slot, "") }
                            }, enabled = !state.busy) { Text("移除") }
                        }
                        OutlinedTextField(optionalReasons[slot], { text ->
                            if (text.length <= ThresholdComparison.MAX_REASON) optionalReasons = ArrayList(optionalReasons).apply { set(slot, text) }
                        }, label = { Text("${group.title}的理由") }, modifier = Modifier.fillMaxWidth())
                    }
                    if (nextEmpty != null) {
                        OutlinedButton(onClick = { choose(nextEmpty.toString()) }, enabled = !state.busy) { Text("添加${group.title.removePrefix("补充")}") }
                    }
                }
            }
            item {
                Button(
                    onClick = {
                        viewModel.saveExamples(TagThresholdExamples(
                            tag.id, checkNotNull(upperId), upperReason, checkNotNull(lowerId), lowerReason,
                        ), selected(OptionalGroup.EXCELLENT), ThresholdSupplements(selected(OptionalGroup.UPPER), selected(OptionalGroup.LOWER)))
                    },
                    enabled = !state.busy && upperId != null && lowerId != null && upperId != lowerId &&
                        upperReason.isNotBlank() && lowerReason.isNotBlank() &&
                        optionalIds.indices.all { optionalIds[it].isBlank() || optionalReasons[it].isNotBlank() },
                ) { Text("保存门槛样例") }
            }
        }
    }

    @Composable
    private fun ReferenceEditor(
        label: String, reasonHint: String, video: ThresholdVideo?, reason: String, change: (String) -> Unit,
        busy: Boolean, pick: () -> Unit,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            video?.let { VideoPreview(it, "样例视频已失效") }
            val action = if (video == null) "选择" else "更换"
            OutlinedButton(onClick = pick, enabled = !busy, modifier = Modifier.semantics { contentDescription = "$action${label}视频" }) {
                Text("${action}视频")
            }
            OutlinedTextField(
                value = reason, onValueChange = { if (it.length <= ThresholdComparison.MAX_REASON) change(it) },
                label = { Text("$label 的理由") }, supportingText = { Text(reasonHint) },
                modifier = Modifier.fillMaxWidth(), minLines = 2,
            )
        }
    }

    @Composable
    private fun Picker(choices: List<ThresholdVideo>, exclude: Set<String>, filterLabel: String, busy: Boolean, select: (ThresholdVideo) -> Unit) {
        var query by rememberSaveable { mutableStateOf("") }
        val filtered = remember(choices, query, exclude) {
            choices.filter { it.id !in exclude && (it.title.contains(query.trim(), true) || it.id.contains(query.trim())) }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Text(filterLabel, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(query, { query = it }, modifier = Modifier.fillMaxWidth(), label = { Text("搜索文案或视频 ID") }, singleLine = true)
            }
            if (!busy && filtered.isEmpty()) item { Text("没有符合条件的本地视频") }
            items(filtered, key = { it.id }) { video ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(8.dp)) {
                        VideoPreview(video, "视频文件缺失")
                        TextButton(onClick = { select(video) }) { Text("选作样例") }
                    }
                }
            }
        }
    }

    @Composable
    private fun Review(state: TagThresholdState, review: ThresholdReviewState) {
        val id = review.row.id
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("「${review.row.tagName}」 · ${review.input.model}", style = MaterialTheme.typography.titleMedium)
                    Text("已完成 ${review.succeeded}/${review.groups.size} 组")
                    if (!review.complete && !state.busy && !review.row.tagDeleted) {
                        val failed = review.steps.filterValues { it.error != null }
                        failed.forEach { (key, step) -> Text("$key · ${step.error}") }
                        Button(onClick = { viewModel.continueReview(id) }) {
                            Text(if (failed.isEmpty()) "继续比较" else "重试未完成的组")
                        }
                    }
                    if (review.row.tagDeleted) Text("本次比较使用的普通标签已删除")
                    if (review.complete && review.candidates.none { it.suggested }) Text("本轮没有达标建议")
                    review.approved?.let { Text("已确认 · ${it.size} 条") }
                }
            }
            item {
                var showExamples by rememberSaveable(id) { mutableStateOf(false) }
                TextButton(onClick = { showExamples = !showExamples }) { Text(if (showExamples) "收起本轮样例" else "查看本轮样例") }
                if (showExamples) {
                    review.input.references.forEach { (code, sample) ->
                        ExampleCard(ThresholdComparison.imageLabel(code), sample.videoId, sample.reason, state.reviewMedia)
                    }
                }
            }
            val candidates = review.candidates.filter { it.initial != null || it.recheck != null }
            items(candidates, key = { it.code }) { candidate ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (candidate.suggested && review.complete && review.approved == null && !review.row.tagDeleted) {
                                Checkbox(
                                    checked = candidate.videoId in review.selected, enabled = !state.busy,
                                    onCheckedChange = { viewModel.setSelected(id, candidate.videoId, it) },
                                )
                            }
                            val label = when {
                                review.approved?.contains(candidate.videoId) == true -> "已确认加「夯」"
                                candidate.differs -> "两次判断不一致 · 优先复核"
                                candidate.suggested -> "建议加「夯」"
                                else -> "比较结果"
                            }
                            Text("${candidate.code} · $label", style = MaterialTheme.typography.titleSmall)
                        }
                        VideoPreview(state.reviewMedia[candidate.videoId], "视频已失效")
                        Finding(id, "初判", candidate.initial)
                        Finding(id, "复核", candidate.recheck)
                        if (review.complete && review.approved == null && !review.row.tagDeleted) {
                            val recorded = candidate.videoId in review.below
                            TextButton(onClick = { viewModel.setBelow(id, candidate.videoId, !recorded) }, enabled = !state.busy) {
                                Text(if (recorded) "撤回略低判断" else "标为略低于门槛")
                            }
                        } else if (candidate.videoId in review.below) {
                            Text("人工确认 · 略低于门槛")
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Finding(id: String, pass: String, finding: ThresholdFinding?) {
        if (finding == null) {
            Text("$pass · 待比较", style = MaterialTheme.typography.bodySmall)
            return
        }
        val status = when (finding.verdict) {
            ThresholdVerdict.REACHES -> "达标"
            ThresholdVerdict.BELOW -> "低于门槛"
            ThresholdVerdict.INSUFFICIENT -> "证据不足"
        }
        Text("$pass · $status", style = MaterialTheme.typography.labelLarge)
        Text(ThresholdComparison.describeReferences(finding.reason), style = MaterialTheme.typography.bodySmall)
        val evidence = listOf(
            finding.code to finding.frames,
            ThresholdComparison.UPPER to finding.upperFrames,
            ThresholdComparison.LOWER to finding.lowerFrames,
        )
        evidence.filter { it.second.isNotEmpty() }.forEach { (code, indices) ->
            val label = ThresholdComparison.imageLabel(code)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, style = MaterialTheme.typography.labelSmall)
                indices.forEach { index ->
                    AsyncImage(viewModel.frame(id, code, index), "$label 第 $index 帧", Modifier.size(46.dp), contentScale = ContentScale.Crop)
                }
            }
        }
    }

    @Composable
    private fun VideoPreview(video: ThresholdVideo?, missing: String) {
        if (video == null) {
            Text(missing, style = MaterialTheme.typography.bodySmall)
            return
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (video.cover != null) AsyncImage(video.cover, null, Modifier.size(52.dp), contentScale = ContentScale.Crop)
            Text(video.title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            val file = video.file
            if (file != null) TextButton(onClick = {
                startActivity(VideoPlayerActivity.createFileIntent(this@TagThresholdActivity, file.path, video.title))
            }) { Text("回看") }
        }
        if (video.file == null) Text(missing, style = MaterialTheme.typography.bodySmall)
    }
}
