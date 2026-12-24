package com.blitz.downloader.activity

import com.blitz.downloader.model.CompositeScope

import com.blitz.downloader.data.mergeCalls
import com.blitz.downloader.data.videoCalls
import com.blitz.downloader.data.VideoBasis
import com.blitz.downloader.data.VisualPreview
import com.blitz.downloader.model.ThresholdBasis
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.graphics.Color
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import com.blitz.downloader.R
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.blitz.downloader.data.PreferenceReview
import com.blitz.downloader.data.SynthesisPlan
import com.blitz.downloader.data.PreferenceSourceReview
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.model.PreferenceJudgment
import coil.compose.AsyncImage
import java.io.File
import com.blitz.downloader.model.PreferenceLearningPolicy
import com.blitz.downloader.model.PreferenceRule
import com.blitz.downloader.model.PreferenceRuleContent
import com.blitz.downloader.model.PreferenceRuleOverride
import com.blitz.downloader.model.PreferenceSource
import com.blitz.downloader.model.TagHierarchy
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitz.downloader.viewmodel.PreferenceLearningViewModel
import com.blitz.downloader.model.StudyKind
import com.blitz.downloader.model.StudyUnit
import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.model.PreferenceManifest

class PreferenceLearningActivity : AppCompatActivity() {
    private val viewModel by viewModels<PreferenceLearningViewModel>()
    private var openedRun by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Activity 的边到边辅助方法会添加装饰层，本项目的全局 View 背景会让它盖住内容。
        WindowCompat.enableEdgeToEdge(window)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.BLACK
        }
        openedRun = intent.getStringExtra(RUN)
        setContent { BlitzTheme { LearningScreen() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openedRun = intent.getStringExtra(RUN)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun LearningScreen() {
        val state by viewModel.state.collectAsState()
        val profiles by viewModel.profiles.collectAsState()
        val runs by viewModel.runs.collectAsState()
        var runId by rememberSaveable { mutableStateOf(openedRun) }
        var version by rememberSaveable { mutableStateOf<Long?>(null) }
        var editingRuleKey by rememberSaveable(version) { mutableStateOf<String?>(null) }
        var confirmDelete by rememberSaveable(version) { mutableStateOf(false) }
        var confirmRetry by rememberSaveable(runId) { mutableStateOf(false) }
        val tag = intent.getLongExtra("videoTag",0)
        var choice by rememberSaveable { mutableStateOf(arrayListOf(if (tag != 0L) StudyKind.VIDEO.name else StudyKind.HISTORY.name)) }
        val kinds = choice.map { StudyKind.valueOf(it) }.toSet()
        val units = remember(runs) { runs.associate { it.runId to studyUnit(it.manifestJson) } }
        val byRun = remember(profiles) { profiles.groupBy { it.runId } }
        val summaryTags = profiles.filter { it.status == "ACTIVE" }.mapNotNull {
            units[it.runId]?.takeIf { u -> u.synthesis }?.tag
        }.toSet()
        var focus by rememberSaveable { mutableLongStateOf(intent.getLongExtra("ruleTag",0L)) }
        var history by rememberSaveable { mutableStateOf(false) }
        val grouped = remember(profiles,units,focus) {
            profiles.filter {
                val unit = units[it.runId]
                unit?.tag != null && unit.kind != StudyKind.HISTORY && (focus == 0L || focus == unit.tag)
            }.groupBy { checkNotNull(units[it.runId]?.tag) }
        }
        val statusByRun = remember(runs,byRun,summaryTags) {
            runs.associate { task ->
                task.runId to studyStatus(task.status,units[task.runId],byRun[task.runId].orEmpty().map { it.displayStatus() },summaryTags)
            }
        }
        val tasks = runs.filter { it.status != "PLANNED" && (focus == 0L || units[it.runId]?.tag == focus) }
        val expired = tasks.filter { it.status == "STALE" }
        val pending = tasks.filter { statusByRun[it.runId] in setOf("QUEUED","RUNNING","MERGING","FAILED","INTERRUPTED","CANCELLED") }
        val finished = tasks - pending.toSet() - expired.toSet()
        var autoPreview by rememberSaveable { mutableStateOf(tag != 0L) }
        LaunchedEffect(state.busy, autoPreview) {
            if (autoPreview && !state.busy) {
                autoPreview = false
                viewModel.plan(kinds)
            }
        }
        val preview = state.preview?.id
        val options = state.preview?.videos.orEmpty()
        var pictureIds by rememberSaveable(preview) { mutableStateOf(state.preview?.pictures.orEmpty()
            .filter { tag == 0L || it.tag == tag }.map { it.tag }.toLongArray()) }
        val pictures = pictureIds.toSet()
        var feedback by rememberSaveable(preview) { mutableStateOf(longArrayOf()) }
        var picked by rememberSaveable(preview) { mutableStateOf<ArrayList<String>?>(null) }
        val keys = picked?.toSet() ?: options.orEmpty().firstOrNull { it.plan?.pair?.tag == tag }
            ?.samples.orEmpty().filter { it.main }.map { it.selectionKey(tag) }.toSet()
        fun changeVideos(ids: Set<String>, checked: Boolean) {
            val current = picked?.toSet() ?: keys
            picked = ArrayList(if (checked) current + ids else current - ids)
        }
        val mergeOnly = state.preview?.mergeOnly == true
        var mergeIds by rememberSaveable(preview) { mutableStateOf(
            state.preview?.existing?.keys.orEmpty().singleOrNull()?.let { longArrayOf(it) } ?: longArrayOf()) }
        val selected = if (mergeOnly) emptyList() else options.flatMap { it.selected(keys) }
        val summaryIds = if (mergeOnly) mergeIds.toSet() else selected.map { it.pair.tag }.toSet()
        var visual by rememberSaveable(preview) { mutableStateOf(false) }
        val visualPlan = state.preview?.takeIf { visual && it.mergeOnly && it.update == null && summaryIds.isNotEmpty() }
        var frames by remember(preview,visual,summaryIds) { mutableStateOf<VisualPreview?>(null) }
        LaunchedEffect(visualPlan?.id,summaryIds) {
            if (visualPlan != null) frames = viewModel.visualPreview(visualPlan,summaryIds)
        }
        val run = runs.firstOrNull { it.runId == runId }
        val review = state.review?.takeIf { it.profile.version == version }
        val canPlan = !state.busy && runs.none { it.status in setOf("QUEUED", "RUNNING", "MERGING") }
        val diagnostics by produceState<List<String>>(emptyList(),run?.runId,run?.status) {
            value = run?.let { viewModel.diagnostics(it.runId).flatMap(::learningDiagnostics) }.orEmpty()
        }
        val back = {
            when {
                state.filterTags != null -> viewModel.closeTagFilter()
                editingRuleKey != null -> editingRuleKey = null
                version != null -> version = null
                runId != null -> { runId = null; confirmRetry = false }
                state.preview != null -> viewModel.closePlan()
                else -> finish()
            }
        }
        LaunchedEffect(openedRun) { if (openedRun != null) { runId = openedRun; version = null } }
        LaunchedEffect(version, state.busy) {
            val selected = version
            if (selected != null && !state.busy && review == null && state.message == null) {
                viewModel.review(selected)
            }
        }
        BackHandler { back() }
        state.filterTags?.let { tags ->
            LearningTagFilter(tags, state.excludedTagIds, onDismiss = { viewModel.closeTagFilter() },
                onConfirm = { viewModel.closeTagFilter(it) })
        }
        if (confirmDelete && review?.profile?.status == "ARCHIVED") {
            val target = review.profile.version
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { com.blitz.downloader.dialog.RoundedDialogTitle("删除版本 $target？") },
                text = { Text("删除后，此版本将从规则列表移除，无法再回滚到此版本。") },
                confirmButton = {
                    TextButton(enabled = !state.busy, onClick = {
                        confirmDelete = false
                        viewModel.deleteArchived(target) { if (version == target) version = null }
                    }) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDelete = false }) { Text("取消") }
                },
            )
        }
        Scaffold(topBar = {
            TopAppBar(
                title = {
                    Text(when {
                        version != null -> "规则审核"
                        runId != null -> "学习任务"
                        state.preview?.update != null -> "更新规则"
                        state.preview != null -> "确认学习计划"
                        focus != 0L -> "规则与融合"
                        else -> "学习我的偏好"
                    })
                },
                navigationIcon = {
                    IconButton(onClick = back) {
                        Icon(painterResource(R.drawable.ic_back_arrow), contentDescription = "返回")
                    }
                },
            )
        }) { insets ->
            Box(
                Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                LazyColumn(
                    Modifier.widthIn(max = 640.dp).fillMaxWidth(),
                    state = key(version,runId,preview,focus) { androidx.compose.foundation.lazy.rememberLazyListState() },
                    contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    state.message?.let { message ->
                        item { Text(message, color = MaterialTheme.colorScheme.error) }
                    }
                    when {
                        version != null -> if (review != null) {
                            item {
                                val shadow = units[review.profile.runId].isCovered(summaryTags)
                                Text("版本 ${review.profile.version} · " + if (shadow)
                                    "已由综合规则替代" else statusText(review.profile.displayStatus()))
                                val reviewUnit = remember(review.profile.manifestJson) { studyUnit(review.profile.manifestJson) }
                                reviewUnit?.let { unit ->
                                    Text(unit.label,style=MaterialTheme.typography.titleMedium)
                                    if(CompositeScope.isGroup(unit.tag)) {
                                        Text("对照刚达标与略低样例，核实支持、反对和证据不足之处。主次调整不等于单项达标。")
                                        unit.corrections?.forEach { (key,line) -> Text("纠偏 #$key · $line") }
                                    }
                                    Text(when {
                                        shadow -> "此标签已使用综合规则。恢复独立规则后才能单独应用。"
                                        review.profile.displayStatus() == "DISABLED" -> "本版本规则已停用。如需启用，请复制为草稿，勾选启用规则后应用。"
                                        unit.kind == StudyKind.FUSION && unit.updateKey != null && review.profile.status == "DRAFT" ->
                                            "本批已按最新判断生成。请核对两份来源，应用将一起启用图文、视频综合和融合规则。"
                                        unit.kind == StudyKind.FUSION -> "仅替代此标签的图文和视频辅助规则。普通偏好、通用条件和两侧人工标准保持独立。"
                                        unit.synthesis -> "应用后替代独立视频规则。如有旧融合版，将恢复分开判断。"
                                        else -> "应用或回滚仅更新这一项，其他学习规则保持不变。"
                                    },style=MaterialTheme.typography.bodySmall)
                                    if (unit.kind == StudyKind.FUSION) {
                                        var show by rememberSaveable(review.profile.version) { mutableStateOf(false) }
                                        TextButton(onClick={ show = !show }) {
                                            Text(if (show) "收起融合来源" else "查看两份原始规则")
                                        }
                                        if (show) review.fusionSources.forEach { (id,body) ->
                                            Text(body)
                                            TextButton(onClick={ version=id; viewModel.clearMessage() }) { Text("查看版本 $id 与学习依据") }
                                        }
                                        if (review.profile.status == "ACTIVE") {
                                            TextButton(enabled=canPlan,onClick={ viewModel.withdrawFusion(review.profile.version) }) {
                                                Text("恢复图文与视频分别判断")
                                            }
                                        }
                                    }
                                    if (unit.tag != null && review.rules.any { it.insufficientEvidence } &&
                                        (unit.kind == StudyKind.VIDEO || unit.kind == StudyKind.FUSION)) {
                                        Text("证据不足，是否重新学习原片？可以先核查现有依据，或选择需要补看的视频。只有确认上传后才会读取并计费。")
                                        TextButton(enabled=canPlan,onClick={
                                            version=null
                                            runId=null
                                            viewModel.plan(setOf(StudyKind.VIDEO),unit.tag)
                                        }) { Text("选择要重新学习的原片") }
                                    }
                                    if (unit.pictureSource != null) {
                                        Text("静态依据 · 复用图文版本 ${unit.pictureSource}")
                                        if (review.rules.any { it.insufficientEvidence }) {
                                            TextButton(enabled=canPlan,onClick={
                                                version=null
                                                runId=null
                                                viewModel.plan(setOf(StudyKind.PICTURES),unit.tag)
                                            }) { Text("重新分析门槛图") }
                                        }
                                    }
                                    if (unit.kind == StudyKind.VIDEO) {
                                        TextButton(enabled=canPlan,onClick={
                                            viewModel.synthesis(unit.tag) { version=null; runId=null }
                                        }) { Text(if (unit.synthesis) "重新综合提炼" else "综合已有视频结果") }
                                    }
                                    if (unit.synthesis && review.profile.status == "ACTIVE") {
                                        var restore by rememberSaveable(review.profile.version) { mutableStateOf(false) }
                                        if (restore) {
                                            Text("撤下当前综合规则后，只使用之前仍有效且已启用的独立规则。若没有，将不再附加视频规则。")
                                            TextButton(onClick={ restore=false }) { Text("取消") }
                                        }
                                        TextButton(enabled=canPlan,onClick={
                                            if (restore) viewModel.restoreIndividual(review.profile.version) else restore=true
                                        }) { Text(if (restore) "确认撤下综合规则" else "恢复独立规则") }
                                    }
                                }
                                if (review.excludedTagCount > 0) {
                                    Text("此版本排除了 ${review.excludedTagCount} 个标签的偏好学习。排除的标签仍按原有打标设置处理。")
                                }
                                if (review.canCheckLegacyRecovery) {
                                    Button(enabled = !state.busy, onClick = { viewModel.recoverThresholdOnlyVersion(review.profile.version) }) {
                                        Text("检查并恢复可用规则")
                                    }
                                } else if (!shadow && review.profile.status == "ACTIVE") {
                                    Button(enabled = !state.busy, onClick = {
                                        val source = review.profile.version
                                        viewModel.copyAsDraft(source) { draft -> if (version == source) version = draft }
                                    }) { Text("复制为草稿") }
                                } else if (!shadow && review.profile.status in setOf("DRAFT", "ARCHIVED")) {
                                    Button(enabled = !state.busy && editingRuleKey == null &&
                                        (units[review.profile.runId]?.kind !in setOf(StudyKind.FUSION,StudyKind.VIDEO) || review.staleThresholdKeys.isEmpty()),
                                        onClick = { viewModel.activate(review.profile.version) }) {
                                        Text(when {
                                            review.profile.status == "ARCHIVED" -> "回滚到此版本"
                                            reviewUnit?.let { it.updateKey != null && it.kind == StudyKind.FUSION } == true ->
                                                "应用本批三份规则"
                                            else -> "应用此草稿"
                                        })
                                    }
                                    if (review.profile.status == "ARCHIVED") {
                                        TextButton(enabled = !state.busy, onClick = { confirmDelete = true }) {
                                            Text("删除此版本", color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                            items(review.rules, key = { it.scopeKey }) { rule ->
                                RuleCard(review, rule, state.sourceDescriptions, state.busy, editingRuleKey) { editingRuleKey = it }
                            }
                        }
                        runId != null -> if (run != null) {
                            item {
                                Text(statusText(statusByRun[run.runId] ?: run.status), style = MaterialTheme.typography.titleMedium)
                                Text(units[run.runId]?.label ?: "原学习计划",style = MaterialTheme.typography.titleLarge)
                                val unit = units[run.runId]
                                if (unit?.kind == StudyKind.FUSION) Text("图文和视频综合规则 · 仅文字")
                                else Text("已处理 ${run.processedCaseCount} 个作品，节点 ${run.completedNodeCount}/${run.plannedNodeCount}")
                                Text(android.text.format.DateFormat.format("yyyy-MM-dd HH:mm",run.updatedAtMillis).toString(),
                                    style=MaterialTheme.typography.bodySmall)
                                run.lastError?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                                if (unit?.updateKey != null && unit.kind == StudyKind.FUSION &&
                                    run.status == "FAILED" && run.lastError?.contains("依据未就绪") == true) {
                                    Text("如需补充动态证据，可另行选择原片。返回不会读取视频。")
                                    TextButton(enabled=canPlan,onClick={
                                        runId=null
                                        viewModel.plan(setOf(StudyKind.VIDEO),unit.tag)
                                    }) { Text("选择要重新学习的原片") }
                                }
                                if (run.status == "STALE") {
                                    ExpiredStudyInfo(unit?.kind,!canPlan,reopen={
                                        runId=null
                                        if (unit?.kind == StudyKind.FUSION) focus=unit.tag ?: 0L
                                        else if (unit?.synthesis == true) viewModel.synthesis(unit.tag) {}
                                        else viewModel.plan(unit?.kind?.let { setOf(it) } ?: kinds,unit?.tag)
                                    },remove={ viewModel.dismissExpired(run.runId) { runId=null } })
                                }
                                if (run.status == "EVIDENCE_READY" || statusByRun[run.runId] == "SUPERSEDED") {
                                    val finding by produceState("",run.runId) { value=viewModel.findings(run.runId) }
                                    LearningCard("原始学习依据") {
                                        Text(finding)
                                        Text(if (unit.isCovered(summaryTags)) "本标签已使用视频综合规则，无需重复审核。"
                                            else "原始依据保留在这里，规则在本标签的综合草稿中审核。",style=MaterialTheme.typography.bodySmall)
                                        TextButton(onClick={
                                            startActivity(Intent(this@PreferenceLearningActivity,TagThresholdActivity::class.java)
                                                .putExtra("videoTag",units[run.runId]?.tag ?: 0L))
                                        }) { Text("查看 AI 推荐与原片") }
                                    }
                                }
                                if (units[run.runId]?.synthesis == true) Text("仅综合文字依据，重试不会重新学习视频。")
                                if (diagnostics.isNotEmpty()) LearningCard("请求记录") {
                                    var all by rememberSaveable(run.runId) { mutableStateOf(false) }
                                    val records = if (all) diagnostics else diagnostics.takeLast(4)
                                    records.forEach { Text(it, style=MaterialTheme.typography.bodySmall) }
                                    if (diagnostics.size > 4) TextButton(onClick={ all = !all }) {
                                        Text(if (all) "收起记录" else "查看全部 ${diagnostics.size} 条记录")
                                    }
                                }
                                if (run.status in setOf("RUNNING", "MERGING", "QUEUED")) {
                                    Text("切到后台或息屏后，学习仍会尝试继续。可从系统通知查看进度。")
                                    TextButton(onClick = viewModel::cancel) { Text("停止本次队列") }
                                }
                                if (run.status in setOf("FAILED", "CANCELLED", "INTERRUPTED")) {
                                    if (confirmRetry) Text("未确认完成的请求可能已计费。重试可能产生额外费用。")
                                    Button(enabled = canPlan, onClick = {
                                        viewModel.start(
                                            run.runId, confirmRetry,
                                            onRetryConfirmationRequired = { confirmRetry = true },
                                        ) { confirmRetry = false }
                                    }) { Text(if (confirmRetry) "确认重试并继续" else if (units[run.runId] != null) "仅重试此项" else "继续未完成任务") }
                                }
                                profiles.filter { it.runId == run.runId }.forEach { profile ->
                                    TextButton(onClick = { version = profile.version; viewModel.clearMessage() }) { Text("查看规则版本 ${profile.version}") }
                                }
                            }
                            val batch = units[run.runId]?.batch
                            if (batch != null) {
                                val siblings = runs.filter { it.status != "PLANNED" && units[it.runId]?.batch == batch }
                                if (siblings.size > 1) {
                                    item { Text("同次学习 · ${siblings.count { it.status in setOf("READY_FOR_REVIEW","EVIDENCE_READY") }}/${siblings.size} 已完成",
                                        style = MaterialTheme.typography.titleMedium) }
                                    items(siblings.filter { it.runId != run.runId },key = { it.runId }) { other ->
                                        TaskRow(units[other.runId]?.label.orEmpty(),statusByRun[other.runId] ?: other.status) { runId = other.runId; viewModel.clearMessage() }
                                    }
                                }
                            }
                        }
                        state.preview != null -> state.preview?.let { plan ->
                            val update = plan.update
                            if (update != null) item {
                                RuleUpdatePreview(plan,canPlan,start={
                                    val one = setOf(update.tag)
                                    viewModel.confirm(one,emptyList(),one) { runId=it }
                                },existing={ viewModel.closePlan(); runId=it },
                                    videos={ viewModel.plan(setOf(StudyKind.VIDEO),update.tag) },
                                    cancel=viewModel::closePlan)
                            } else item {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    val videoOnly = plan.kinds == setOf(StudyKind.VIDEO)
                                    LearningCard("学习范围") {
                                        Text(when {
                                            mergeOnly && visual -> "综合已有视频结果 · 文字与门槛图"
                                            mergeOnly -> "综合已有视频结果 · 文字重新提炼"
                                            videoOnly -> "仅学习夯门槛视频，请至少勾选一条原片。"
                                            else -> plan.kinds.joinToString(" · ") { it.title }
                                        })
                                        Text("视频按标签生成综合草稿。应用前，原有有效规则继续生效。",style=MaterialTheme.typography.bodySmall)
                                        if (mergeOnly) {
                                            StudyCheck("视觉增强提炼","加看选中组的门槛图，按图片用量额外计费。关闭时只发文字。两种方式都不上传原片。",
                                                visual,!state.busy) { visual = it }
                                            if (visual && summaryIds.isEmpty()) Text("请先选择要增强的组")
                                            if (visualPlan != null && frames == null) Text("正在本机核对门槛图…")
                                        }
                                        if (plan.excluded.isNotEmpty()) Text("已排除 ${plan.excluded.size} 个标签")
                                        plan.warnings.forEach { Text(it,color=MaterialTheme.colorScheme.error) }
                                    }
                                    plan.history?.let { history ->
                                        LearningCard("普通偏好学习") {
                                            Text("${history.cases} 个作品，计划最多发送 ${history.images} 张低分辨率证据图")
                                            Text("${history.leaves} 次提炼，预计 0–${history.mergeEstimate} 次合并")
                                            history.providers.forEachIndexed { index, provider ->
                                                Text("${index + 1}. ${provider.providerId} · ${provider.modelId}")
                                            }
                                            Text("将发送计划内的文案、标签、逐标签判断、已有视觉特征与证据图。确认后才会调用服务。")
                                        }
                                    }
                                    if (plan.pictures.isNotEmpty()) LearningCard("夯门槛图文学习 · 已选 ${pictures.size} 组") {
                                        Text("OpenAI · ${plan.pictureModel?.modelId}。分批发送门槛图、标签、通用规则和判断依据，多批会再按标签合并。可复用已同步的图片，不上传原片。")
                                        for (row in plan.pictures) StudyCheck("${row.name} × 夯 · ${row.count} 张",
                                            "${row.roles} · ${row.batches} 次图文" + if (row.batches > 1) " + ${mergeCalls(row.batches)} 次文字" else "",
                                            row.tag in pictures,!state.busy) { on ->
                                            pictureIds = (if (on) pictures + row.tag else pictures - row.tag).toLongArray()
                                        }
                                    }
                                    for ((scope,lines) in plan.corrections) if(scope in pictures && lines.isNotEmpty()) {
                                        LearningCard("${state.tagNames[scope] ?: "综合审美"}纠偏 · 选填") {
                                            Text("勾选的文字随综合图文任务提炼，增加输入用量，不上传这些作品的原片。")
                                            for((id,line) in lines) StudyCheck("反馈 #$id",line,id in feedback,!state.busy) { on ->
                                                feedback=(if(on) feedback.toSet()+id else feedback.toSet()-id).toLongArray()
                                            }
                                        }
                                    }
                                    if (mergeOnly) {
                                        plan.existing.forEach { (id, sources) ->
                                            val pair = sources.first().plan.pair
                                            val checked = id in summaryIds
                                            androidx.compose.material3.OutlinedCard(Modifier.fillMaxWidth()) {
                                                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                                                    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).toggleable(checked,enabled=!state.busy,role=Role.Checkbox) {
                                                        mergeIds = (if (it) summaryIds + id else summaryIds - id).toLongArray()
                                                    },verticalAlignment=Alignment.CenterVertically) {
                                                        Checkbox(checked,onCheckedChange=null,modifier=Modifier.padding(end=12.dp))
                                                        Text("${pair.name} × 夯",style=MaterialTheme.typography.titleMedium)
                                                    }
                                                    Text(SynthesisPlan(sources,plan.common).counts)
                                                    frames?.errors?.get(id)?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                                                    frames?.plans?.get(id)?.let { images ->
                                                        var show by rememberSaveable(plan.id,id) { mutableStateOf(false) }
                                                        TextButton(onClick={ show = !show }) {
                                                            Text(if (show) "收起图片清单" else "查看将发送的 ${images.labels.size} 张门槛图")
                                                        }
                                                        if (show) Text(images.labels.joinToString("\n"),style=MaterialTheme.typography.bodySmall)
                                                    }
                                                    Text("按当前判断综合 · 复用 ${sources.size} 份，其中历史结论 ${sources.count { it.historical }} 份")
                                                    Text(if (id in summaryTags) "将生成新版综合草稿" else "保留已启用的独立规则，审核后切换",
                                                        style=MaterialTheme.typography.bodySmall)
                                                }
                                            }
                                        }
                                    } else if (options.isNotEmpty()) {
                                        Text("夯门槛视频学习", style=MaterialTheme.typography.titleMedium)
                                        Text("两条主样例同时勾选时一起对照，其他每条独立学习。未勾选的原片不上传。",style=MaterialTheme.typography.bodyMedium)
                                        options.orEmpty().forEach { item ->
                                            androidx.compose.material3.OutlinedCard(Modifier.fillMaxWidth()) {
                                                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                                                    val group = item.plan?.pair
                                                    val samples = item.samples
                                                    if (group == null) {
                                                        Text("${item.name} × 夯", style = MaterialTheme.typography.titleMedium)
                                                    } else {
                                                        val ids = samples.mapTo(mutableSetOf()) { it.selectionKey(group.tag) }
                                                        StudyGroupCheck("${item.name} × 夯", ids.count { it in keys }, ids.size, !state.busy) {
                                                            changeVideos(ids, it)
                                                        }
                                                    }
                                                    if (item.error.isNotBlank()) Text(item.error, color=MaterialTheme.colorScheme.error)
                                                    if (group == null) return@Column
                                                    val prior = plan.existing[group.tag].orEmpty()
                                                    if (prior.isNotEmpty()) Text("可复用已有文字依据 · ${SynthesisPlan(prior,plan.common).counts}。勾选原片会重新学习该视频。",style=MaterialTheme.typography.bodySmall)
                                                    samples.forEach { sample ->
                                                        val id = sample.selectionKey(group.tag)
                                                        val checked = id in keys
                                                        val clip = sample.clip
                                                        val status = if (clip.hash in item.reusable) "预计复用" else "新上传"
                                                        androidx.compose.material3.Surface(
                                                            shape=MaterialTheme.shapes.medium,
                                                            color=if (checked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                                                        ) {
                                                            Row(Modifier.fillMaxWidth().toggleable(checked, enabled = !state.busy, role = Role.Checkbox) {
                                                                changeVideos(setOf(id), it)
                                                            }.padding(vertical=12.dp,horizontal=8.dp),verticalAlignment=Alignment.CenterVertically) {
                                                                Checkbox(checked, onCheckedChange=null, enabled = !state.busy, modifier=Modifier.padding(end=10.dp))
                                                                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                                                                    Text("${sample.title} · $status",style=MaterialTheme.typography.titleSmall)
                                                                    Text(ThresholdBasis.describe(clip.reason),style=MaterialTheme.typography.bodyMedium)
                                                                    Text("${clip.id} · ${android.text.format.Formatter.formatFileSize(this@PreferenceLearningActivity,clip.bytes)}",style=MaterialTheme.typography.bodySmall)
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        if (selected.isNotEmpty()) {
                                            LearningCard("已选 ${selected.sumOf { it.clips.size }} 条原片 · ${selected.size} 次视频请求") {
                                                Text("gpt-6.3-astra 可能多次读取并计费。所选完整 MP4 可能含音轨，在 OpenAI 长期保存。仅主样例与另行授权的自动复核共享。移除最后一处样例引用后自动清理，也可在云端资料管理中移除。")
                                            }
                                        }
                                    }
                                    val calls = summaryIds.sumOf { id ->
                                        val incoming = selected.filter { it.pair.tag == id }.map { VideoBasis("", it) }
                                        videoCalls(SynthesisPlan.select(incoming + plan.existing[id].orEmpty()).size)
                                    }
                                    if (summaryIds.isNotEmpty()) LearningCard("按标签综合 · $calls 次" + if (visual) "请求" else "文字请求") {
                                        Text("OpenAI ${plan.pictureModel?.modelId.orEmpty()} · 按用量计费。综合使用已有观察、判断依据、修订、标签定义和通用规则。多批汇总会附带各批分析。")
                                        if (visual && frames?.plans?.keys == summaryIds) {
                                            Text("每组仅最终提炼附图，共 ${frames?.plans?.values?.sumOf { it.labels.size }} 张。可复用已同步图片，缺少的按当前云端设置发送。")
                                        }
                                    }
                                    Text("本次共 ${(if (plan.history == null) 0 else 1) + pictures.size + selected.size + summaryIds.size} 项任务")
                                    Text("各项依次执行。开始后可切到后台，允许通知后可查看进度。")
                                    Button(
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = !state.busy && (!visual || frames?.plans?.keys == summaryIds) &&
                                            (summaryIds.isEmpty() || plan.pictureModel != null) &&
                                            (plan.history != null || pictures.isNotEmpty() || summaryIds.isNotEmpty()),
                                        onClick = { viewModel.confirm(pictures,selected,summaryIds,feedback.toSet(),if (visual) frames?.plans else null) { runId = it } },
                                    ) { Text(if (visual) "确认发送门槛图并提炼" else if (mergeOnly) "确认综合提炼" else if (selected.isEmpty()) "确认开始" else "确认上传并开始学习") }
                                    TextButton(onClick = viewModel::closePlan, modifier = Modifier.fillMaxWidth()) { Text("返回概览") }
                                }
                            }
                        }
                        else -> {
                            if (pending.isNotEmpty()) {
                                item { Text("进行中与可重试 · ${pending.size}",style=MaterialTheme.typography.titleMedium) }
                                items(pending,key={ it.runId }) { task ->
                                    TaskRow(units[task.runId]?.label ?: "原学习计划",task.status) {
                                        runId=task.runId; viewModel.clearMessage()
                                    }
                                }
                            }
                            if (focus != 0L) {
                                item { TextButton(onClick={ focus=0L }) { Text("查看全部学习与规则") } }
                            } else {
                                item {
                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        LearningCard("选择学习内容") {
                                            StudyKind.entries.filterNot { it == StudyKind.FUSION }.forEach { kind ->
                                                val hint = when (kind) {
                                                    StudyKind.HISTORY -> "从未移除的历史判断中学习普通标签"
                                                    StudyKind.PICTURES -> "对照门槛图与理由，不上传视频"
                                                    StudyKind.VIDEO -> "读取选中的原片，分析动态差异并推荐画面"
                                                    StudyKind.FUSION -> return@forEach
                                                }
                                                StudyCheck(kind.title,hint,kind in kinds,canPlan) { on ->
                                                    choice = ArrayList(if (on) choice + kind.name else choice - kind.name)
                                                }
                                            }
                                        }
                                        state.overview?.let { overview ->
                                            if (StudyKind.HISTORY in kinds) LearningCard("普通偏好资料") {
                                                Text("可用案例 ${overview.cases} · 有证据图 ${overview.photos}")
                                                Text("人工正例 ${overview.positive} · 人工负例 ${overview.negative}")
                                                var stats by rememberSaveable { mutableStateOf(false) }
                                                if (stats) overview.sources.forEach { (source, count) -> Text("${sourceText(source)} $count") }
                                                TextButton(onClick={ stats = !stats }) { Text(if (stats) "收起统计" else "查看案例来源") }
                                                if (overview.cases == 0) Text(if (overview.hasVideoSamples)
                                                    "暂无图文案例，仍可预览夯门槛视频学习计划。" else "审核 AI 建议或手动增删标签可积累学习案例。")
                                            }
                                            LearningCard("普通偏好进度") {
                                                Text("普通偏好已启用 ${profiles.count { it.status == "ACTIVE" && units[it.runId]?.kind == StudyKind.HISTORY }} 个版本 · 普通偏好待更新 ${overview.pending} 个作品")
                                                if (overview.pending >= PreferenceLearningPolicy.UPDATE_THRESHOLD) {
                                                    Text("已有至少 20 个作品新增或更新了判断。")
                                                }
                                            }
                                        }
                                        if (!state.configured) Text("请在设置中启用 AI 建议并配置可用服务。")
                                        TextButton(onClick = viewModel::openTagFilter, enabled = canPlan,
                                            modifier = Modifier.fillMaxWidth()) {
                                            Text(if (state.excludedTagIds.isEmpty()) "排除学习标签" else
                                                "排除学习标签 · 已选 ${state.excludedTagIds.size} 个")
                                        }
                                        Button(
                                            modifier = Modifier.fillMaxWidth(),
                                            enabled = canPlan && state.configured && kinds.isNotEmpty(),
                                            onClick = { viewModel.plan(kinds) },
                                        ) { Text(if (state.busy) "正在核对资料…" else if (state.excludedTagIds.isNotEmpty()) "预览筛选后的学习计划"
                                            else if (kinds == setOf(StudyKind.HISTORY)) "预览普通偏好学习" else "预览学习计划") }

                                    }
                                }
                                item {
                                    androidx.compose.material3.FilledTonalButton(enabled=canPlan && state.configured,
                                        modifier=Modifier.fillMaxWidth(),onClick={ viewModel.synthesis(null) {} }) {
                                        Text("综合已有视频结果")
                                    }
                                }
                            }
                            if (grouped.isNotEmpty() || focus != 0L) item {
                                Text("按标签管理夯门槛",style=MaterialTheme.typography.titleMedium)
                            }
                            val tagIds = if (focus != 0L) listOf(focus) else grouped.keys.toList()
                            items(tagIds,key={ "group-$it" }) { tagId ->
                                val option = state.fusions[tagId]?.takeIf {
                                    tagId !in state.excludedTagIds && CompositeScope.lead(tagId) !in state.excludedTagIds && it.input.modifier !in state.excludedTagIds
                                }
                                ThresholdRuleCard(state.tagNames[tagId] ?: "标签 #$tagId",grouped[tagId].orEmpty(),units,
                                    option,canPlan,open={ version=it; viewModel.clearMessage() },
                                    fuse={ target -> viewModel.fuse(target) { runId=it } },
                                    update={ viewModel.previewUpdate(tagId) },
                                    combine={ viewModel.synthesis(tagId) {} },
                                    pictures={ viewModel.plan(setOf(StudyKind.PICTURES),tagId) },
                                    videos={ viewModel.plan(setOf(StudyKind.VIDEO),tagId) })
                            }
                            if (focus == 0L) {
                                val ordinary = profiles.filter { units[it.runId]?.tag == null }
                                if (ordinary.isNotEmpty()) item { Text("普通偏好与旧版草稿",style=MaterialTheme.typography.titleMedium) }
                                items(ordinary,key={ it.version }) { row ->
                                    TextButton(onClick={ version=row.version; viewModel.clearMessage() }) {
                                        Text("版本 ${row.version} · ${statusText(row.displayStatus())}" +
                                            (units[row.runId]?.let { " · ${it.label}" } ?: ""))
                                    }
                                }
                            }
                            if (expired.isNotEmpty() && focus == 0L) item {
                                StudyCard("已过期 · ${expired.size} 项") {
                                    Text("删除仅清理过期任务，不影响规则、原始依据和推荐帧。",style=MaterialTheme.typography.bodySmall)
                                    TextButton(enabled=!state.busy,onClick={ viewModel.dismissExpired(null) {} }) {
                                        Text("清空过期任务",color=MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                            if (finished.isNotEmpty() || expired.isNotEmpty()) item {
                                TextButton(onClick={ history = !history }) {
                                    Text(if (history) "收起学习记录" else "查看学习记录（${finished.size+expired.size}）")
                                }
                            }
                            if (history) items(expired + finished,key={ it.runId }) { task ->
                                TaskRow(units[task.runId]?.label ?: "原学习计划",statusByRun.getValue(task.runId)) {
                                    runId=task.runId; viewModel.clearMessage()
                                }
                            }
                            item { TextButton(onClick=viewModel::refresh,enabled=!state.busy) { Text("刷新概览") } }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun LearningTagFilter(
        tags: List<TagEntity>, initiallyExcluded: Set<Long>, onDismiss: () -> Unit, onConfirm: (Set<Long>) -> Unit,
    ) {
        var excluded by rememberSaveable(initiallyExcluded) { mutableStateOf(initiallyExcluded.toLongArray()) }
        var query by rememberSaveable { mutableStateOf("") }
        val selected = excluded.toSet()
        val parents = remember(tags) { tags.associate { it.tagName to it.parentTagName } }
        val paths = remember(tags) {
            tags.associate { tag ->
                tag.id to (TagHierarchy.ancestorsOf(tag.tagName, parents).asReversed() + tag.tagName)
            }
        }
        val groups = remember(tags) {
            val idsByName = tags.associate { it.tagName to it.id }
            tags.associate { tag ->
                tag.id to (TagHierarchy.descendantsOf(tag.tagName, parents).mapNotNull { idsByName[it] }.toSet() + tag.id)
            }
        }
        val visible = tags.filter { tag -> paths.getValue(tag.id).any { it.contains(query.trim(), ignoreCase = true) } }
            .sortedBy { paths.getValue(it.id).joinToString("\u0000") }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { com.blitz.downloader.dialog.RoundedDialogTitle("排除学习标签") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("选中的标签只从本次学习范围排除。选中分类会同时排除其子标签。")
                    OutlinedTextField(query, { query = it }, label = { Text("搜索标签或分类") }, singleLine = true)
                    if (visible.isEmpty()) Text("没有匹配的标签")
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(visible, key = { it.id }) { tag ->
                            val group = groups.getValue(tag.id)
                            val checked = when {
                                selected.containsAll(group) -> ToggleableState.On
                                group.any { it in selected } -> ToggleableState.Indeterminate
                                else -> ToggleableState.Off
                            }
                            Row(
                                Modifier.fillMaxWidth().triStateToggleable(state = checked, role = Role.Checkbox, onClick = {
                                    excluded = (if (checked == ToggleableState.On) selected - group else selected + group).toLongArray()
                                }).padding(start = (12 * (paths.getValue(tag.id).size - 1).coerceAtMost(3)).dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TriStateCheckbox(checked, onClick = null)
                                Text(if (group.size > 1) "${tag.tagName}（含子标签）" else tag.tagName)
                            }
                        }
                    }
                    TextButton(onClick = { excluded = LongArray(0) }, enabled = selected.isNotEmpty()) { Text("清空排除") }
                }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
            confirmButton = { TextButton(onClick = { onConfirm(selected) }) { Text("确认筛选") } },
        )
    }

    @Composable
    private fun LearningCard(title: String, content: @Composable () -> Unit) = StudyCard(title,content)

    @Composable
    private fun AestheticReport(report: com.blitz.downloader.model.AestheticAnalysis, version: Long, edited: Boolean) {
        var open by rememberSaveable(version) { mutableStateOf(false) }
        androidx.compose.material3.OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("完整审美分析",style=MaterialTheme.typography.titleMedium)
                if (report.visualCount > 0) Text("视觉增强 · ${report.visualCount} 张门槛图",style=MaterialTheme.typography.labelLarge)
                Text(report.comparison,style=MaterialTheme.typography.bodyMedium)
                val levels = mapOf("explicit" to "人工明确","supported" to "多例支持","tentative" to "待验证")
                Text(levels.map { (id,title) -> "$title ${report.inferences.count { it.level == id }}" }.joinToString(" · "),
                    style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
                report.warning?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                if (open) {
                    Text("共同点与干扰因素",style=MaterialTheme.typography.titleSmall)
                    Text(report.shared)
                    Text("属性表现与组合",style=MaterialTheme.typography.titleSmall)
                    Text(report.combinations)
                    report.inferences.forEach { item ->
                        androidx.compose.material3.HorizontalDivider()
                        Text("${levels[item.level]} · ${item.claim}",style=MaterialTheme.typography.titleSmall)
                        Text(item.evidence)
                        Text("反例与验证 · ${item.counterexample}",style=MaterialTheme.typography.bodyMedium)
                        Text("依据 · ${item.sources.joinToString("、")}",style=MaterialTheme.typography.bodySmall)
                    }
                    Text("局限与补证",style=MaterialTheme.typography.titleSmall)
                    Text(report.limits)
                    Text("日常分析只使用下方执行规则。"+if (edited) "本报告保留编辑前的推断。" else "待验证推测仅供审核。",
                        style=MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick={ open = !open }) { Text(if (open) "收起分析" else "展开证据与推测") }
            }
        }
    }

    @Composable
    private fun RuleCard(
        review: PreferenceReview, rule: PreferenceRule, descriptions: Map<String, PreferenceSourceReview>,
        busy: Boolean, editingRuleKey: String?, onEdit: (String?) -> Unit,
    ) {
        val edit = review.overrides[rule.scopeKey] ?: PreferenceRuleOverride()
        val edited = edit.editedContent
        val content = edited ?: rule.content
        val coverage = review.coverage[rule.scopeKey]
        val draft = review.profile.status == "DRAFT"
        val staleThreshold = rule.scopeKey in review.staleThresholdKeys
        var expanded by rememberSaveable { mutableStateOf(false) }
        Card(Modifier.fillMaxWidth(),shape=MaterialTheme.shapes.medium,
            colors=androidx.compose.material3.CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val names = rule.tagIds.map { review.tagNames[it] ?: "#$it" }
                val title = if (rule.scope == "threshold") names.sortedBy { it == "夯" }.joinToString(" × ")
                else names.joinToString("、").ifBlank { "全局" }
                Text(title,
                    style = MaterialTheme.typography.titleMedium)
                if (staleThreshold) Text(when {
                    review.fusionSources.isNotEmpty() -> "融合来源已变化，已回到仍有效的原规则。请按当前版本重新融合。"
                    review.videoCounts != null -> "依据或通用规则已变化，请重新综合提炼"
                    else -> "门槛样例已更新 · 旧学习规则暂停使用"
                })
                if (draft && editingRuleKey == rule.scopeKey) {
                    RuleEditor(content, rule.content, edited != null, busy, onCancel = { onEdit(null) }) { changed ->
                        viewModel.edit(review.profile.version, rule.scopeKey, edit.copy(text = null, content = changed)) {
                            onEdit(null)
                        }
                    }
                    return@Column
                }
                review.videoDetails[rule.scopeKey]?.let { detail ->
                    val counts = review.videoCounts
                    var showSources by rememberSaveable(review.profile.version) { mutableStateOf(false) }
                    if (counts != null) {
                        Text(counts,style=MaterialTheme.typography.bodyMedium)
                        TextButton(onClick={ showSources = !showSources }) { Text(if (showSources) "收起原始学习依据" else "查看原始学习依据") }
                    }
                    if (counts == null || showSources) Text(detail,style=MaterialTheme.typography.bodyMedium)
                    if (edited != null) Text("已采用人工编辑的规则")
                    TextButton(onClick = {
                        startActivity(Intent(this@PreferenceLearningActivity,TagThresholdActivity::class.java)
                            .putExtra("videoTag",rule.tagIds.firstOrNull { review.tagNames[it] != "夯" } ?: 0L))
                    }) { Text("查看 AI 推荐与原片") }
                }
                if (rule.scope == "threshold") {
                    val report = rule.analysis
                    if (report != null) {
                        AestheticReport(report, review.profile.version, edited != null)
                    } else if (review.videoDetails[rule.scopeKey] == null || review.videoCounts != null) {
                        Text("此版本没有完整审美分析。重新提炼可生成对照报告，原版本保留。",style=MaterialTheme.typography.bodySmall)
                    }
                    Text("日常执行规则",style=MaterialTheme.typography.titleSmall)
                }
                Text(content.criteria)
                val conditions = listOf("支持" to content.positiveSignals, "反例" to content.negativeSignals,
                    "替换条件" to content.replacementConditions, "共存条件" to content.coexistenceConditions)
                conditions.filter { it.second.isNotEmpty() }.forEach { (name, details) ->
                    Text("$name · ${details.joinToString("、")}")
                }
                if (draft) {
                    TextButton(enabled = !busy && editingRuleKey == null, onClick = { onEdit(rule.scopeKey) }) {
                        Text("编辑规则")
                    }
                }
                if (!staleThreshold && rule.insufficientEvidence) Text(if (edit.reviewed) "资料不足 · 已人工审核" else "资料不足 · 待核实")
                val unit = remember(review.profile.version) { studyUnit(review.profile.manifestJson) }
                if (unit?.kind == StudyKind.PICTURES) {
                    Text("本组门槛图 · ${coverage?.evidenceIds?.size ?: 0} 条样例")
                } else if (unit?.kind !in setOf(StudyKind.VIDEO,StudyKind.FUSION)) {
                Text("正例 ${coverage?.positiveIds?.size ?: 0} · 反例 ${coverage?.negativeIds?.size ?: 0} · 未知 ${coverage?.unknownIds?.size ?: 0} · 图证 ${coverage?.evidenceIds?.size ?: 0}")
                TextButton(enabled = !busy, onClick = {
                    expanded = !expanded
                    if (expanded) viewModel.sources(rule.representativeCaseIds)
                }) { Text(if (expanded) "收起来源" else "查看来源") }
                if (expanded) rule.representativeCaseIds.forEach { id ->
                    val type = listOfNotNull(
                        "正例".takeIf { id in coverage?.positiveIds.orEmpty() },
                        "反例".takeIf { id in coverage?.negativeIds.orEmpty() },
                        "未知来源".takeIf { id in coverage?.unknownIds.orEmpty() },
                        "含图证".takeIf { id in coverage?.evidenceIds.orEmpty() },
                    ).joinToString(" · ")
                    val source = descriptions[id]
                    Text("$id $type ${source?.desc.orEmpty()}")
                    source?.decisions?.filter { rule.scope != "threshold" && (rule.scope == "global" || it.tagId in rule.tagIds) }?.forEach { decision ->
                        val label = review.tagNames[decision.tagId] ?: "#${decision.tagId}"
                        val judgment = when (decision.judgment) {
                            PreferenceJudgment.POSITIVE -> "支持"
                            PreferenceJudgment.NEGATIVE -> "反对"
                            PreferenceJudgment.UNKNOWN -> "未知"
                        }
                        Text("$label · $judgment · ${sourceText(decision.source)}")
                    }
                    source?.thresholdDecisions?.filter(rule::covers)?.forEach { decision ->
                        val judgment = when (decision.kind) {
                            "UPPER" -> "刚达标样例"
                            "LOWER" -> "略低样例"
                            "EXCELLENT" -> "优秀案例"
                            else -> if (decision.positive) "人工确认达标" else "人工确认略低"
                        }
                        Text(judgment)
                        Text(ThresholdBasis.describe(decision.reason))
                    }
                    source?.imagePath?.takeIf { id in coverage?.evidenceIds.orEmpty() }?.let { path ->
                        AsyncImage(model = File(path), contentDescription = "案例证据图",
                            modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp))
                    }
                }
                }
                if (draft && !staleThreshold) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(edit.enabled, enabled = !busy, onCheckedChange = {
                            viewModel.edit(review.profile.version, rule.scopeKey, edit.copy(enabled = it))
                        })
                        Text("启用规则")
                    }
                    if (rule.insufficientEvidence && !edit.reviewed) {
                        TextButton(enabled = !busy, onClick = {
                            viewModel.edit(review.profile.version, rule.scopeKey, edit.copy(reviewed = true))
                        }) { Text("已核查，确认使用") }
                    }
                }
            }
        }
    }

    @Composable
    private fun RuleEditor(
        current: PreferenceRuleContent, original: PreferenceRuleContent, hasEdit: Boolean, busy: Boolean,
        onCancel: () -> Unit, onSave: (PreferenceRuleContent?) -> Unit,
    ) {
        val labels = listOf("判断标准", "支持", "反例", "替换条件", "共存条件")
        val currentFields = current.editorFields()
        val originalFields = original.editorFields()
        var values by rememberSaveable { mutableStateOf(currentFields) }
        fun conditions(index: Int, previous: List<String>): List<String> =
            if (values[index] == currentFields[index]) previous
            else values[index].lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        val updated = PreferenceRuleContent(
            criteria = if (values[0] == currentFields[0]) current.criteria else values[0].trim(),
            positiveSignals = conditions(1, current.positiveSignals),
            negativeSignals = conditions(2, current.negativeSignals),
            replacementConditions = conditions(3, current.replacementConditions),
            coexistenceConditions = conditions(4, current.coexistenceConditions),
        )
        val restored = hasEdit && values.contentEquals(originalFields)
        val body = updated.body
        val length = body.codePointCount(0, body.length)
        val limit = PreferenceLearningPolicy.MAX_RULE_LENGTH
        val canSave = restored || (updated.criteria.isNotBlank() && length <= limit && updated != current)
        Text("条件每行一条，可以留空。")
        labels.forEachIndexed { index, label ->
            OutlinedTextField(value = values[index], onValueChange = { text ->
                values = values.copyOf().also { it[index] = text }
            }, enabled = !busy, label = { Text(label) }, modifier = Modifier.fillMaxWidth(), maxLines = 4)
        }
        Text("$length/$limit 字", color = if (length > limit && !restored) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant)
        if (hasEdit) {
            TextButton(enabled = !busy && !restored, onClick = { values = originalFields }) { Text("恢复模型原文") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = canSave && !busy, onClick = { onSave(updated.takeUnless { restored }) }) { Text("保存修改") }
            TextButton(enabled = !busy, onClick = onCancel) { Text("取消") }
        }
    }

    private fun PreferenceRuleContent.editorFields() = arrayOf(
        criteria, positiveSignals.joinToString("\n"), negativeSignals.joinToString("\n"),
        replacementConditions.joinToString("\n"), coexistenceConditions.joinToString("\n"),
    )

    companion object {
        private const val RUN = "run"
        fun intent(context: Context, runId: String? = null) = Intent(context, PreferenceLearningActivity::class.java)
            .putExtra(RUN, runId)
    }
}

private fun studyUnit(json: String): StudyUnit? = PreferenceJson.decode<PreferenceManifest>(json)?.unit

internal fun statusText(status: String): String = when (status) {
    "QUEUED" -> "排队中"
    "PLANNED" -> "等待开始"
    "RUNNING" -> "正在提炼"
    "MERGING" -> "正在合并"
    "READY_FOR_REVIEW" -> "等待审核规则"
    "EVIDENCE_READY" -> "视频依据已保存"
    "SUPERSEDED" -> "已由综合规则替代"
    "FINISHED" -> "已完成"
    "FAILED" -> "失败"
    "INTERRUPTED" -> "已中断"
    "CANCELLED" -> "已取消"
    "STALE" -> "计划已过期，请重新预览"
    "DRAFT" -> "草稿"
    "ACTIVE" -> "已启用"
    "DISABLED" -> "已停用"
    "ARCHIVED" -> "已归档"
    "INVALID" -> "版本已失效"
    else -> status
}

private fun sourceText(source: PreferenceSource): String = when (source) {
    PreferenceSource.HUMAN_CONFIRM -> "人工确认"
    PreferenceSource.HUMAN_ADD -> "人工新增"
    PreferenceSource.HUMAN_REMOVE -> "人工删除或拒绝"
    PreferenceSource.HUMAN_REPLACE -> "人工接受替换"
    PreferenceSource.HUMAN_COEXIST -> "人工接受共存"
    PreferenceSource.AUTO_EXISTING -> "已有标签自动处理"
    PreferenceSource.SKIPPED -> "跳过或撤销"
    PreferenceSource.LEGACY_UNKNOWN -> "历史来源未知"
}
