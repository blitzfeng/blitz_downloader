package com.blitz.downloader.activity

import com.blitz.downloader.model.CompositeScope
import com.blitz.downloader.model.Attribution
import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.dialog.AttributionDialog

import android.os.Bundle
import android.net.Uri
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import com.blitz.downloader.data.SampleFilter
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
import androidx.compose.runtime.produceState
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
import com.blitz.downloader.model.ThresholdBasis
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
        var target by rememberSaveable { mutableStateOf(intent.getLongExtra("videoTag",0)) }
        LaunchedEffect(state.tags,state.busy) {
            if (target!=0L && !state.busy) state.tags.find { it.id==target }?.let {
                target = 0
                viewModel.chooseTag(it)
            }
        }
        var commonRulesDraft by rememberSaveable { mutableStateOf<String?>(null) }
        var editor by rememberSaveable { mutableStateOf(false) }
        var picking by rememberSaveable { mutableStateOf<String?>(null) }
        val revisionAtOpen = remember(editor) { state.savedExamplesCount }
        LaunchedEffect(state.savedExamplesCount) {
            if (state.savedExamplesCount > revisionAtOpen) editor = false
        }

        val comparing = state.busy && state.openId != null && state.opened?.complete != true
        DisposableEffect(comparing) {
            if (comparing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onDispose { if (comparing) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        val back = {
            when {
                state.check != null -> viewModel.closeCheck()
                commonRulesDraft != null -> commonRulesDraft = null
                picking != null -> picking = null
                editor -> editor = false
                state.openId != null && !state.busy -> viewModel.closeReview()
                else -> finish()
            }
        }
        BackHandler(enabled = state.check != null || commonRulesDraft != null || editor || state.openId != null) { back() }
        val title = when {
            state.check != null -> "检查门槛图"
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
                val frameCheck = state.check
                when {
                    frameCheck != null -> ThresholdFrameCheck(
                        frameCheck, state.tag?.tagName, state.busy,
                        check = { all -> viewModel.checkFrames(if (all) null else state.tag?.id) },
                        remove = viewModel::deleteFrames,
                    )
                    commonRules != null -> CommonRulesEditor(commonRules, { commonRulesDraft = it }) {
                        viewModel.saveCommonRules(commonRules)
                        commonRulesDraft = null
                    }
                    editor && state.tag != null -> Editor(state, picking) { picking = it }
                    opened != null -> Review(state, opened)
                    state.openId == null -> Overview(
                        state, editCommonRules = { commonRulesDraft = state.commonRules.orEmpty() },
                        edit = { editor = true },
                    )
                }
            }
        }
    }

    @Composable
    private fun Overview(state: TagThresholdState, editCommonRules: () -> Unit, edit: () -> Unit) {
        var selectingTag by remember { mutableStateOf(false) }
        var confirmRemoval by remember(state.examples) { mutableStateOf(false) }
        if (confirmRemoval) state.examples?.let { pair ->
            androidx.compose.material3.AlertDialog(onDismissRequest={ confirmRemoval=false },
                title={ com.blitz.downloader.dialog.RoundedDialogTitle("移除这组主样例？") },
                text={ Text("移除刚达标和略低两侧及理由，自动清理无其他主样例引用的云端视频。保留本地视频、补充样例和优秀案例。") },
                confirmButton={ TextButton(onClick={ confirmRemoval=false; viewModel.removeMainExamples(pair) }) { Text("确认移除") } },
                dismissButton={ TextButton(onClick={ confirmRemoval=false }) { Text("取消") } })
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                if (state.tags.isEmpty() && !state.busy) Text("暂无可用于 AI 优选的普通标签")
                if (state.tags.isNotEmpty()) Box {
                    OutlinedButton(onClick = { selectingTag = true }, enabled = !state.busy) {
                        Text(if(CompositeScope.isGroup(state.tag?.id)) "切换到单项门槛" else "普通标签 · ${state.tag?.tagName.orEmpty()}")
                    }
                    DropdownMenu(expanded = selectingTag, onDismissRequest = { selectingTag = false }) {
                        state.tags.filter { it.id>0 }.forEach { tag ->
                            DropdownMenuItem(text = { Text(tag.tagName) }, onClick = {
                                selectingTag = false
                                viewModel.chooseTag(tag)
                            })
                        }
                    }
                }
            }
            if(!state.fromSelection) item {
                CompositeSettings(state.tag?.id,state.tags,state.configuredGroups,state.busy,viewModel::chooseTag)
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
            state.tag?.let { tag ->
                val pair = state.examples
                item {
                    StudyCard(if(tag.id==CompositeScope.KEY) "通用综合样例" else if(tag.id<0) tag.tagName else "门槛样例") {
                        Text(if (pair == null) "请先选择刚达标和略低两条主样例" else
                            "主样例 2 · 补充 ${state.supplements.byCode().size} · 优秀 ${state.excellent.size}",
                            style=MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            Button(onClick=edit,enabled=!state.busy) { Text("编辑样例") }
                            if (pair != null) OutlinedButton(enabled=!state.busy,onClick={
                                startActivity(PreferenceLearningActivity.intent(this@TagThresholdActivity)
                                    .putExtra("ruleTag",tag.id))
                            }) { Text("规则与融合") }
                        }
                        if (pair != null) TextButton(enabled=!state.busy,onClick={
                            startActivity(PreferenceLearningActivity.intent(this@TagThresholdActivity)
                                .putExtra("videoTag",tag.id))
                        }) { Text("预览视频学习计划") }
                    }
                }
                item {
                    ExampleCard(ThresholdComparison.UPPER_LABEL, pair?.upperVideoId, pair?.upperReason, state.examplesMedia, tag.id)
                }
                item {
                    ExampleCard(ThresholdComparison.LOWER_LABEL, pair?.lowerVideoId, pair?.lowerReason, state.examplesMedia, tag.id)
                }
                items(state.supplements.byCode().entries.toList(), key = { it.value.videoId }) { (code, sample) ->
                    ExampleCard(ThresholdComparison.imageLabel(code), sample.videoId, sample.reason, state.examplesMedia, tag.id)
                }
                items(state.excellent, key = { it.videoId }) { sample ->
                    ExampleCard("优秀案例 · 亮点参考", sample.videoId, sample.reason, state.examplesMedia, tag.id)
                }
                if (pair != null) item {
                    TextButton(onClick={ confirmRemoval=true },enabled=!state.busy) {
                        Text("移除主样例",color=MaterialTheme.colorScheme.error)
                    }
                }
            }
            item { Text("通用设置与维护",style=MaterialTheme.typography.titleMedium) }
            item {
                Card(onClick = editCommonRules, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
                OutlinedButton(onClick = { viewModel.checkFrames(state.examples?.tagId) },
                    enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("检查门槛图") }
                Text("在本机筛查模糊、曝光异常和疑似无关的图。逐张勾选并确认后才删除，不删原视频。",
                    style = MaterialTheme.typography.bodySmall)
            }
            item { VideoSettingsPanel(supportFragmentManager) }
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
    private fun ExampleCard(title: String, id: String?, reason: String?, media: Map<String, ThresholdVideo>, tagId: Long? = null) {
        androidx.compose.material3.OutlinedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                if (id == null) Text("尚未设置")
                else {
                    val video = media[id]
                    VideoPreview(video, "样例视频已失效")
                    Text(ThresholdComparison.describeReferences(ThresholdBasis.describe(reason.orEmpty())))
                    if (tagId != null && video?.file != null) {
                        androidx.compose.runtime.key(tagId, id, video.file, title, reason) {
                            when (title) {
                                ThresholdComparison.UPPER_LABEL -> VideoFrameReview(tagId,video,"upper")
                                ThresholdComparison.LOWER_LABEL -> VideoFrameReview(tagId,video,"lower")
                                else -> VideoFrameReview(tagId,video)
                            }
                        }
                    }
                }
            }
        }
    }

    private enum class OptionalGroup(val title: String, val needsModifier: Boolean?) {
        UPPER("补充刚达标样例", true), LOWER("补充略低样例", false), EXCELLENT("优秀案例", null)
    }

    @Composable
    private fun Editor(state: TagThresholdState, picking: String?, choose: (String?) -> Unit) {
        val tag = checkNotNull(state.tag)
        val overall=CompositeScope.isGroup(tag.id)
        val lead=CompositeScope.lead(tag.id)
        var encoded by rememberSaveable(tag.id) { mutableStateOf(PreferenceJson.encode(state.annotations)) }
        val annotations=remember(encoded) { PreferenceJson.decode<Map<String,Attribution>>(encoded).orEmpty() }
        var target by rememberSaveable { mutableStateOf<String?>(null) }
        val names=state.tags.filter { it.id>0 }.associate { it.id to it.tagName }
        @Composable fun attributes(id:String?) {
            if(overall && id!=null) TextButton(onClick={target=id}) {
                Text(annotations[id]?.describe(names) ?: if(lead!=null) "标注辅助属性（选填）" else "标注相关属性与主次（选填）")
            }
        }
        if(overall) target?.let { id ->
            AttributionDialog(names,annotations[id] ?: Attribution(),dismiss={target=null},lockedLead=lead) { a ->
                encoded=PreferenceJson.encode(annotations+(id to a))
                target=null
            }
        }
        var upperId by rememberSaveable(tag.id) { mutableStateOf(state.examples?.upperVideoId) }
        var lowerId by rememberSaveable(tag.id) { mutableStateOf(state.examples?.lowerVideoId) }
        var upperReason by rememberSaveable(tag.id) { mutableStateOf(state.examples?.upperReason.orEmpty()) }
        var lowerReason by rememberSaveable(tag.id) { mutableStateOf(state.examples?.lowerReason.orEmpty()) }

        fun samples(group: OptionalGroup) = when (group) {
            OptionalGroup.UPPER -> state.supplements.upper
            OptionalGroup.LOWER -> state.supplements.lower
            OptionalGroup.EXCELLENT -> state.excellent
        }
        var groups by rememberSaveable(tag.id) { mutableStateOf(ArrayList(OptionalGroup.entries.flatMap { group ->
            samples(group).map { group.name }
        })) }
        var optionalIds by rememberSaveable(tag.id) { mutableStateOf(ArrayList(OptionalGroup.entries.flatMap { group ->
            samples(group).map { it.videoId }
        })) }
        var optionalReasons by rememberSaveable(tag.id) { mutableStateOf(ArrayList(OptionalGroup.entries.flatMap { group ->
            samples(group).map { it.reason }
        })) }
        // 选片时编辑列表暂时离开组合，保留原滚动位置供取消返回。
        val editorList = rememberLazyListState()
        var returnIndex by rememberSaveable(tag.id) { mutableStateOf<Int?>(null) }
        fun openPicker(slot: String, itemKey: String = slot) {
            returnIndex = editorList.layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey }?.index
            choose(slot)
        }
        val slots = groups.map { OptionalGroup.valueOf(it) }
        val selectedIds = listOfNotNull(upperId, lowerId) + optionalIds.filter { it.isNotBlank() }
        val media by produceState(state.examplesMedia, selectedIds) {
            value = viewModel.selectedVideos(selectedIds)
        }
        if (picking != null) {
            val slot = picking.toIntOrNull()
            val adding = OptionalGroup.entries.find { it.name == picking }
            val reserved = buildList {
                if (picking != ThresholdComparison.UPPER) upperId?.let(::add)
                if (picking != ThresholdComparison.LOWER) lowerId?.let(::add)
                addAll(optionalIds.filterIndexed { i, id -> i != slot && id.isNotBlank() })
            }.toSet()
            val needsModifier = when (picking) {
                ThresholdComparison.UPPER -> true
                ThresholdComparison.LOWER -> false
                else -> adding?.needsModifier ?: slot?.let { slots.getOrNull(it)?.needsModifier }
            }
            val filter = SampleFilter(
                ordinaryTag = if (overall) null else tag.tagName,
                needsModifier = if (overall) null else needsModifier,
                reserved = reserved,
            )
            val filterLabel = if(overall) "${tag.tagName} · 全部可读视频，不要求已有标签" else when (needsModifier) {
                true -> "已标记「${tag.tagName}」和「夯」"
                false -> "已标记「${tag.tagName}」，尚未标记「夯」"
                null -> "已标记「${tag.tagName}」"
            }
            val referenceId = when (picking) {
                ThresholdComparison.LOWER -> upperId
                ThresholdComparison.UPPER -> lowerId
                else -> if (needsModifier == true) lowerId ?: upperId else upperId ?: lowerId
            }
            val reference = media[referenceId]
            val referenceLabel = if (referenceId == upperId) ThresholdComparison.UPPER_LABEL else ThresholdComparison.LOWER_LABEL
            fun select(video: ThresholdVideo) {
                when (picking) {
                    ThresholdComparison.UPPER -> { upperId = video.id; upperReason = "" }
                    ThresholdComparison.LOWER -> { lowerId = video.id; lowerReason = "" }
                    else -> if (adding != null) {
                        groups = ArrayList(groups).apply { add(adding.name) }
                        optionalIds = ArrayList(optionalIds).apply { add(video.id) }
                        optionalReasons = ArrayList(optionalReasons).apply { add("") }
                    } else {
                        optionalIds = ArrayList(optionalIds).apply { set(checkNotNull(slot), video.id) }
                        optionalReasons = ArrayList(optionalReasons).apply { set(checkNotNull(slot), "") }
                    }
                }
                // 新样例插入在添加按钮原来的位置，更换样例则沿用原卡片的位置。
                returnIndex?.let { editorList.requestScrollToItem(it) }
                choose(null)
            }
            SamplePicker(viewModel, filter, filterLabel, reference, referenceLabel) { video ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(8.dp)) {
                        VideoPreview(video, "视频文件缺失")
                        SampleTags(video)
                        TextButton(onClick = { select(video) }) { Text("选作样例") }
                    }
                }
            }
            return
        }
        fun selected(group: OptionalGroup) = slots.indices.filter { slots[it] == group && optionalIds[it].isNotBlank() }
            .map { ThresholdReference(optionalIds[it], optionalReasons[it]) }

        LazyColumn(
            state = editorList,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Text("「${tag.tagName}」", style = MaterialTheme.typography.titleMedium) }
            item(key = ThresholdComparison.UPPER) {
                ReferenceEditor(ThresholdComparison.UPPER_LABEL, "例如，眼神自然，动作也很放松。",
                    media[upperId], upperReason, { upperReason = it }, state.busy) {
                    openPicker(ThresholdComparison.UPPER)
                }
                attributes(upperId)
            }
            item(key = ThresholdComparison.LOWER) {
                ReferenceEditor(ThresholdComparison.LOWER_LABEL, "例如，表情有些刻意。",
                    media[lowerId], lowerReason, { lowerReason = it }, state.busy) {
                    openPicker(ThresholdComparison.LOWER)
                }
                attributes(lowerId)
            }
            OptionalGroup.entries.forEach { group ->
                val members = slots.indices.filter { slots[it] == group }
                item {
                    Text("${group.title} · ${members.size}" + if (!overall && group == OptionalGroup.EXCELLENT) " / 2" else "",
                        style = MaterialTheme.typography.titleMedium)
                }
                items(members, key = { "sample:${optionalIds[it]}" }) { slot ->
                    StudyCard(group.title) {
                        VideoPreview(media[optionalIds[slot]], "样例视频已失效")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { openPicker(slot.toString(), "sample:${optionalIds[slot]}") }, enabled = !state.busy) { Text("更换视频") }
                            TextButton(onClick = {
                                groups = ArrayList(groups).apply { removeAt(slot) }
                                optionalIds = ArrayList(optionalIds).apply { removeAt(slot) }
                                optionalReasons = ArrayList(optionalReasons).apply { removeAt(slot) }
                            }, enabled = !state.busy) { Text("移除") }
                        }
                        attributes(optionalIds[slot])
                        BasisEditor(group.title, "可以简短写下特别在意的地方。", optionalReasons[slot], state.busy) { text ->
                            optionalReasons = ArrayList(optionalReasons).apply { set(slot, text) }
                        }
                    }
                }
                if (overall || group != OptionalGroup.EXCELLENT || members.size < 2) item(key = group.name) {
                    OutlinedButton(onClick = { openPicker(group.name) }, enabled = !state.busy) {
                        Text("添加${group.title.removePrefix("补充")}")
                    }
                }
            }
            item {
                val saved = state.examples
                val changed = saved != null && (
                    (overall && annotations!=state.annotations) || saved.upperVideoId != upperId || saved.lowerVideoId != lowerId ||
                    saved.upperReason != ThresholdBasis.normalize(upperReason) ||
                    saved.lowerReason != ThresholdBasis.normalize(lowerReason) ||
                    OptionalGroup.entries.any { group ->
                        selected(group).map { it.copy(reason = ThresholdBasis.normalize(it.reason)) }.sortedBy { it.videoId } != samples(group)
                    })
                if (changed) Text(
                    "保存后，受影响的旧规则会暂停。仅修改判断方式或文字，可到「规则与融合」复用观察更新，不必重学原片。保存不扣费。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp))
            }
            item {
                Button(
                    onClick = {
                        viewModel.saveExamples(TagThresholdExamples(
                            tag.id, checkNotNull(upperId), upperReason, checkNotNull(lowerId), lowerReason,
                        ), selected(OptionalGroup.EXCELLENT), ThresholdSupplements(selected(OptionalGroup.UPPER), selected(OptionalGroup.LOWER)),annotations)
                    },
                    enabled = !state.busy && upperId != null && lowerId != null && upperId != lowerId,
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
            if (video != null) BasisEditor(label, reasonHint, reason, busy, change)
        }
    }

    @Composable
    private fun BasisEditor(label: String, hint: String, value: String, busy: Boolean, change: (String) -> Unit) {
        var expanded by remember { mutableStateOf(false) }
        // 具体原因留空时仅在编辑期间保持输入框，保存后按自主分析处理。
        val note = ThresholdBasis.text(value).ifBlank { "" }
        val mode = if (value.isNotEmpty() && value.isBlank()) ThresholdBasis.SPECIFIC else ThresholdBasis.mode(value)
        Box {
            OutlinedButton(onClick = { expanded = true }, enabled = !busy) {
                Text("判断方式 · ${mode.label} ▾")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                ThresholdBasis.entries.forEach { choice ->
                    DropdownMenuItem(text = { Text(choice.label) }, onClick = {
                        expanded = false
                        if (mode != choice) change(when (choice) {
                            ThresholdBasis.AUTO -> ""
                            ThresholdBasis.OVERALL -> ThresholdBasis.overall(note)
                            ThresholdBasis.SPECIFIC -> note.ifBlank { " " }
                        })
                    })
                }
            }
        }
        if (mode != ThresholdBasis.AUTO) {
            val overall = mode == ThresholdBasis.OVERALL
            OutlinedTextField(value = note, enabled = !busy, onValueChange = {
                if (it.length <= ThresholdComparison.MAX_REASON)
                    change(if (overall) ThresholdBasis.overall(it) else it.ifBlank { " " })
            }, label = { Text(if (overall) "审美备注（选填）" else "$label 的理由（选填）") },
                supportingText = {
                    Text(if (overall) "例如，感觉太网红脸，少了自然感。只提示个人感受，留空仍按整体审美判断。"
                        else "$hint 留空按 AI 自主分析保存。")
                }, modifier = Modifier.fillMaxWidth())
        } else {
            Text("按样例角色分析，无需填理由。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    @Composable
    private fun SampleTags(video: ThresholdVideo) {
        val status = when {
            video.hasModifier -> ThresholdComparison.MODIFIER
            video.tagNames.isEmpty() -> "未打标签"
            else -> "未标夯"
        }
        val otherTags = video.otherTagNames
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(status, style = MaterialTheme.typography.labelLarge,
                color = if (video.hasModifier) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            if (otherTags.isNotEmpty()) {
                Text(otherTags.joinToString(" · "), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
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
