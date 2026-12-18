package com.blitz.downloader.activity

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.*
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitz.downloader.viewmodel.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Date

@Composable
internal fun DiagnosticButton(id: Long, label: String = "漏判诊断") {
    val c = LocalContext.current
    TextButton(onClick = { openDiagnostic(c, id) }) {
        Text(label)
    }
}

internal fun openDiagnostic(context: Context, analysisId: Long) {
    context.startActivity(Intent(context, DiagnosticActivity::class.java).putExtra("analysis", analysisId))
}

class DiagnosticActivity : AppCompatActivity() {
    private val vm by viewModels<DiagnosticViewModel>()
    override fun onRestart() {
        super.onRestart()
        // 设置页可能已断开旧会话或清理了本案，返回时重新核对，保留页面草稿。
        val id = intent.getLongExtra("analysis",0L)
        if (id != 0L) vm.init(id)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getLongExtra("analysis",0L)
        if (savedInstanceState == null || vm.state.value == DiagnosticState()) vm.init(id)
        setContent {
            BlitzTheme {
                val state by vm.state.collectAsState()
                MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(primary = Color(0xFF4055B5))) {
                    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                        .safeDrawingPadding().imePadding()) {
                        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 6.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            TextButton(onClick = { if (state.plan != null) vm.dismissPlan() else finish() }) { Text("返回") }
                            Text(if (id == 0L) "诊断设置和历史" else "漏判诊断",Modifier.weight(1f),
                                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            if (id != 0L && state.plan == null) DiagnosticButton(0L,"设置和历史")
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        if (state.message.isNotEmpty()) Text(state.message, Modifier.padding(12.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer)
                        if (state.busy) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                TextButton(onClick = vm::cancel) { Text("取消操作") }
                                Hint("取消无法撤回已发出的请求。")
                            }
                        }
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            if (id == 0L) Settings(state,vm) else Detail(state,vm)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun Heading(label: String) {
    Text(label, Modifier.fillMaxWidth().semantics { heading() },
        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface)
}

@Composable private fun Section(title: String, body: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth().padding(vertical = 6.dp),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Heading(title)
            body()
        }
    }
}

@Composable private fun ExclusionNotice(works: List<ExcludedWork>) {
    if (works.isEmpty()) return
    val context = LocalContext.current
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = Color(0xFFFFF3DC), contentColor = Color(0xFF623D0A)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val uncertain = works.any { it.uncertain }
            Text(if (uncertain) "旧记录无法区分部分来源" else "当次历史案例已移除", fontWeight = FontWeight.Bold)
            Text(if (uncertain) "旧记录合并保存了门槛和历史来源。下列作品已移出历史参考，无法确认是否会重发其历史内容，已暂停发送。"
                else "当次用过下列历史案例，包括可能仅以文字提供的案例。移除后不能随独立复查或追问再次发送。",
                style = MaterialTheme.typography.bodyMedium)
            var showAll by remember(works) { mutableStateOf(false) }
            for (work in if (showAll) works else works.take(2)) {
                OutlinedButton(onClick = {
                    context.startActivity(AiReferenceManageActivity.removedIntent(context, work.id))
                }, modifier = Modifier.fillMaxWidth()) { Text("查看${work.label}") }
            }
            if (works.size > 2) {
                OutlinedButton(onClick = { showAll = !showAll }) {
                    Text(if (showAll) "收起列表" else "查看全部 ${works.size} 条移除记录")
                }
            }
            Text("可以保留移除状态并回到视频重新分析。新分析可能收费。点作品可查看「已移除」，仅在希望重新启用该历史案例时恢复。",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
@Composable private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

// 仅对协议生成的完整证据行分段，旧记录和非结构化文字原样保留。
private val evidenceLine = Regex("""可见 (.+?) · 支持 (.+?) · 反对 (.+?) · 尚缺 (.+)""")

internal fun diagnosticResultText(value: String) = buildAnnotatedString {
    val emphasis = SpanStyle(fontWeight = FontWeight.SemiBold)
    value.split('\n').forEachIndexed { index, line ->
        if (index > 0) append('\n')
        val evidence = evidenceLine.matchEntire(line)
        if (evidence == null) {
            if (index == 0) withStyle(emphasis) { append(line) } else append(line)
        } else {
            listOf("可见", "支持", "反对", "尚缺").forEachIndexed { i, label ->
                if (i > 0) append('\n')
                withStyle(emphasis) { append(label) }
                append(" " + evidence.groupValues[i + 1])
            }
        }
    }
}

@Composable
private fun ResultBlock(label: String, value: String) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, Modifier.semantics { heading() }, style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(remember(value) { diagnosticResultText(value) }, Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun DiagnosticComparison(tag: String, first: String, result: String, offline: Boolean) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Heading(tag)
        ResultBlock("首次分析", first)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ResultBlock(if (offline) "本地核对" else "独立复查", result)
    }
}

@Composable private fun ExpandableText(text: String, name: String) {
    var expanded by rememberSaveable(text) { mutableStateOf(false) }
    var overflow by remember(text) { mutableStateOf(false) }
    Text(text, maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
        onTextLayout = { if (!expanded) overflow = it.hasVisualOverflow })
    if (overflow || expanded) OutlinedButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "收起$name" else "显示全部$name")
    }
}

@Composable private fun Choice(label: String, selected: Boolean, help: String? = null, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(selected, role = Role.Checkbox) { click() },
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox(selected,null,Modifier.padding(10.dp))
        Column {
            Text(label)
            help?.let { Hint(it) }
        }
    }
}
private fun <T> List<T>.flip(item: T) = if (item in this) this - item else this + item

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun Settings(state: DiagnosticState, vm: DiagnosticViewModel) {
    val c = LocalContext.current
    val prefs = AppSettings.diagnostics(c)
    var agent by remember { mutableStateOf(prefs.getBoolean("agent",false)) }
    var focus by remember { mutableStateOf(AppSettings.focus(c).map { it.toString() }) }
    var edit by rememberSaveable { mutableStateOf(false) }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Section("诊断资料") {
                Text(DiagnosticStorage.notice)
                Text("占用 ${state.total / 1024} KiB · 不自动删除")
            }
            Section("追问和首次分析") {
                Choice("Agent 连续对话",agent) {
                    agent = !agent
                    prefs.edit().putBoolean("agent",agent).putString("epoch",newUuid()).apply()
                }
                Hint("开关立即生效，不发请求。关闭后由手机挑选上下文，旧会话断开。开启后可用 OpenAI 连续追问，服务商可能保存资料并对历史计费。两种方式都要联网。")
                Hint("点下方重点标签展开或收起。勾选后立即保存，以后分析会请 AI 逐项说明，最多 5 项，可能影响结果和费用。")
                OutlinedButton(onClick = { edit = !edit }) { Text("重点标签 ${focus.size}/5 · ${focus.map { state.tags[it] ?: "已失效 #$it" }.joinToString()}") }
                if (edit) {
                    Hint("取消已失效项可释放名额。")
                    (focus + state.tags.keys).distinct().forEach { id ->
                        Choice(state.tags[id] ?: "失效 #$id",id in focus) {
                            if (id in focus || focus.size < 5) {
                                focus = focus.flip(id)
                                prefs.edit().putStringSet("focus",focus.toSet()).apply()
                            }
                        }
                    }
                }
            }
            Section("清理本机档案") {
                Hint("按分析时间选择范围，先预览数量。确认后永久删除对应原图副本、规则快照和问答，保留原视频、标签与受保护的案例。")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.previewCleanup(true) }) { Text("预览超过 7 天") }
                    OutlinedButton(onClick = { vm.previewCleanup(false) }) { Text("预览全部清理") }
                }
                if (state.cleanup.isNotEmpty()) {
                    Text("跳过人工案例及异常档案。清理不影响服务商留存。")
                    val pics = state.cleanup.sumOf { m -> m.files.count { it.purpose == "image" } }
                    Button(onClick = { vm.clear(state.cleanup) }) { Text("确认清理 ${state.cleanup.size} 案 · $pics 张图") }
                    OutlinedButton(onClick = vm::dismissCleanup) { Text("取消清理") }
                }
            }
            Spacer(Modifier.height(10.dp))
            Heading("历史分析")
            Hint("点一条查看当次资料。仅摘要的记录没有原图。可在列表末尾加载更早的记录。")
        }
        items(state.history,key = { it.id }) {
            DiagnosticButton(it.id,"#${it.id} · ${it.awemeId}\n${Date(it.createdAtMillis)} · ${it.model}" +
                if (it.analysisUuid == null) " · 仅摘要" else "")
        }
        if (state.history.isNotEmpty()) item { OutlinedButton(onClick = vm::more) { Text("加载更早记录") } }
    }
}

@Composable private fun Picture(id: String, ref: Attachment, extra: ByteArray? = null) {
    val context = LocalContext.current
    val bytes by produceState<ByteArray?>(null,id,ref,extra) {
        value = extra ?: withContext(Dispatchers.IO) { runCatching { DiagnosticStorage.archive(context).image(id,ref) }.getOrNull() }
    }
    Text("${ref.label} · ${ref.width}×${ref.height} · ${ref.detail} " + (ref.estimatedMs?.let { "约 ${frameTime(it)}" } ?: ""))
    if (bytes != null) AsyncImage(bytes, ref.label,Modifier.fillMaxWidth().heightIn(max = 440.dp))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun Detail(state: DiagnosticState, vm: DiagnosticViewModel) {
    val row = state.row ?: return
    val rebuildHint = "如需重建，请回到视频重新分析。将以当前配置生成新记录，输入可能变化。"
    val d = state.dossier
    if (d == null) {
        Heading("分析 #${row.id} · ${row.awemeId}")
        Text("原图不可用，不能复查。历史建议 ${row.suggestedTagIds.ifBlank { "无" }}")
        if (state.pending) Button(onClick = vm::retry) { Text("检查存储权限和空间后仅重试归档") }
        Text(rebuildHint)
        return
    }
    val s = d.snapshot
    val context = LocalContext.current
    val prefs = AppSettings.diagnostics(LocalContext.current)
    val listState = rememberLazyListState()
    val lastTurn = d.events.lastOrNull { it.kind == "conversations" }?.id
    var targets by rememberSaveable { mutableStateOf(listOf<String>()) }
    // 已提交的附图只属于该轮，续问需要显式重新选择。
    var selected by remember(lastTurn) { mutableStateOf(listOf<Attachment>()) }
    var enlarged by remember { mutableStateOf<Attachment?>(null) }
    var showDetails by rememberSaveable { mutableStateOf(false) }
    var question by rememberSaveable(lastTurn) { mutableStateOf("") }
    var reason by rememberSaveable { mutableStateOf("") }
    var picking by rememberSaveable { mutableStateOf(false) }
    var editingFrames by remember { mutableStateOf<Long?>(null) }
    val originalTimes = remember(s) {
        s.pictures.filter { it.label.matches(Regex("图[1-8]")) }.mapNotNull { it.estimatedMs }.distinct()
    }
    editingFrames?.takeIf { d.trusted }?.let { requested ->
        KeyFrameEditor(s.awemeId, vm::originalVideo, originalTimes, requested.takeIf { it >= 0 }) {
            editingFrames = null
        }
    }
    var learn by rememberSaveable { mutableStateOf(false) }
    var extra by rememberSaveable { mutableStateOf(false) }
    var summary by rememberSaveable { mutableStateOf(true) }
    var clear by rememberSaveable { mutableStateOf(false) }
    var reviewId by rememberSaveable { mutableStateOf<String?>(null) }
    var retry by rememberSaveable(lastTurn) { mutableStateOf<String?>(null) }
    val chats = d.events.filter { it.kind == "conversations" && it.answer.isNotBlank() }
    var history by remember(chats.size) { mutableStateOf(chats.takeLast(3).map { it.id }) }
    var local by rememberSaveable { mutableStateOf(false) }
    val agent = prefs.getBoolean("agent",false) && !local
    var fresh by remember(state.previous) { mutableStateOf(false) }
    val continuing = agent && state.previous != null && !fresh &&
        (reviewId == null || reviewId == state.previous.diagnosis)
    val plan = state.plan
    if (picking && d.usable) {
        LocalFramePicker("从原视频补图", "选用这张补图",
            state.extra?.first?.estimatedMs ?: enlarged?.takeIf { it.label.startsWith("图") }?.estimatedMs ?: 0,
            vm::originalVideo, { picking = false }) { ms, bytes ->
            vm.useFrame(ms, bytes)
            extra = true
            picking = false
        }
    }
    if (plan != null) {
        BackHandler { vm.dismissPlan() }
        val e = plan.event
        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
            Section("发送预览 · ${e.connection}") {
                ExclusionNotice(state.excluded)
                Text(if (e.kind == "diagnoses") "定向复查 · 只发原始输入和所选目标，不含旧回答、人工纠正、补图或对话。"
                    else if (e.agent) "云端${if (plan.previous != null) "续问" else "新会话"}，服务商可能保存资料并收取历史上下文费用。" else "手机组织 · 本次联网，不续用云端会话。")
                if (e.kind == "diagnoses") Text(e.targets.map { s.vocabulary[it] }.joinToString())
                Text("附图 · " + e.pictures.joinToString { it.label }.ifEmpty { "无" })
                if (plan.omitted.isNotEmpty()) Hint("超过文字预算，已省略第 ${plan.omitted.joinToString()} 轮。")
                if (e.scope.isNotBlank()) Text(e.scope)
                if (e.question.isNotBlank()) Text(e.question)
                if (state.excluded.isEmpty()) Hint("尚未发送。确认后会把以上资料发给该服务，可能产生费用。")
                Button(onClick = { vm.send(plan) }, modifier = Modifier.fillMaxWidth(),
                    enabled = !state.busy && state.excluded.isEmpty()) { Text("确认发送一次 · 可能收费") }
                OutlinedButton(onClick = vm::dismissPlan, modifier = Modifier.fillMaxWidth()) { Text("返回编辑") }
            }
        }
        return
    }
    LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Column(Modifier.padding(horizontal = 4.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("分析 #${row.id} · ${row.awemeId}", style = MaterialTheme.typography.labelLarge)
                Hint("${row.provider} / ${row.model} · 规则版本 ${s.version ?: "无"}")
                Hint("用量 ${s.usage ?: "未知"} · 尝试顺序 ${s.attempts.joinToString()}")
                if (!d.trusted) Text("外部档案，仅供核对，不能发送或学习")
                if (d.issues.isNotEmpty()) {
                    Text("原始资料不完整，不能复查。")
                    Text(d.issues.joinToString("\n"))
                    Text(rebuildHint)
                }
                if (s.redacted) Text("原输入有敏感内容已脱敏，不能按原条件复查")
            }
            ExclusionNotice(state.excluded)
            Section("本地检查 · 离线") {
                Hint("点选标签查看当时的判断，再点取消选择。可多选复查，人工纠正只选一项。未返回不代表不符合。")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (s.vocabulary.keys + state.tags.keys).distinct().forEach { id ->
                        FilterChip(id in targets,{ targets = targets.flip(id) },
                            label = { Text(s.vocabulary[id] ?: state.tags[id].orEmpty()) })
                    }
                }
                targets.forEach { id ->
                    Text("${s.vocabulary[id] ?: state.tags[id]} · ${s.localCheck(id)}\n当次说明 ${s.focus[id] ?: "未记录"}")
                }
                if (d.usable && targets.isNotEmpty()) {
                    OutlinedButton(onClick = { vm.saveCheck(targets) }, enabled = !state.busy) {
                        Text("保留本次离线检查")
                    }
                    Hint("只在本机保存所选标签的判断，不会发给 AI。")
                }
            }
            if (d.usable) Section("独立复查") {
                Hint("用当次完整资料重新判断，不附带旧回答。预览不联网，确认发送后可能收费。")
                val blockedTag = targets.any { it !in s.vocabulary || s.vocabulary[it] != state.tags[it] }
                when {
                    targets.isEmpty() -> Hint("请先在上方选择要复查的标签。")
                    blockedTag -> Hint("已选标签中有当次未参评、已停用或已改名的项，请取消这些选择。")
                    else -> Text("已选 · " + targets.joinToString { s.vocabulary[it].orEmpty() })
                }
                Button(onClick = {
                    vm.preview("",targets,false,false,emptyList(),false,null,emptyList(),null)
                }, modifier = Modifier.fillMaxWidth(),
                    enabled = !state.busy && targets.isNotEmpty() && !blockedTag && !s.redacted) {
                    Text("预览独立复查 · 一次多标签")
                }
                if (state.excluded.isNotEmpty()) Hint("有作品已从历史参考移除，目前只能在本机预览。")
            }
            Section("当次发送的规则") {
                Hint("这里保留当时发给 AI 的内容。当前完整的学习规则可在「学习我的偏好」查看。")
                ExpandableText(remember(s.rules) {
                    s.rules.entries.joinToString("\n") { "${it.key} ${it.value}" }.ifBlank { "未记录规则" }
                }, "规则")
                OutlinedButton(onClick = { showDetails = !showDetails }) {
                    Text(if (showDetails) "收起处理详情" else "查看未发送原因和候选处理")
                }
                if (showDetails) {
                    ExpandableText("未发送\n" + s.omitted.entries.joinToString("\n").ifBlank { "无记录" }, "未发送项")
                    ExpandableText("应用处理\n" + s.processing.joinToString("\n").ifBlank { "无记录" }, "处理记录")
                    ExpandableText("原始候选 ${s.raw}\n可审核结果 ${s.result}\n可见特征 ${s.visual}", "候选详情")
                }
            }
            Section("当次图片") {
                if (d.trusted) {
                    OutlinedButton(enabled = !state.busy, onClick = { editingFrames = -1L }) {
                        Text("重新选帧 / 手动替换")
                    }
                    Hint("本机预览下次分析的关键帧，可播放原视频逐张替换。保存后仅影响本作品的新分析，不会重发。")
                }
                Hint("点图号展开或收起。图 0 是封面，其余是本片关键帧。时间为估算值。")
                fun group(prefix: String) = s.pictures.filter { it.label.startsWith(prefix) }
                for (prefix in listOf("图","门槛","历史")) {
                    val pictures = group(prefix)
                    if (pictures.isEmpty()) continue
                    if (prefix == "门槛") Hint("门槛图来自其他样例，用于比较是否达到「夯」。在「夯门槛样例」可为以后的分析指定画面。")
                    if (prefix == "历史") Hint("历史图来自同作者的过往案例，帮助 AI 理解你的偏好。")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        pictures.forEach { pic ->
                            FilterChip(enlarged == pic, { enlarged = if (enlarged == pic) null else pic },
                                label = { Text(pic.label) })
                        }
                    }
                }
                enlarged?.let { pic ->
                    if (pic.label.startsWith("历史") && d.usable) {
                        OutlinedButton(onClick = {
                            context.startActivity(AiReferenceManageActivity.createIntent(context, s.awemeId))
                        }) { Text("管理历史参考案例") }
                        Hint("在案例列表点「检查参考图」可筛查并删除历史引用。这里和独立复查仍保留当次图片。")
                    }
                    if (pic.label.startsWith("门槛")) {
                        val label = s.parts.getOrNull(s.parts.indexOfFirst { it.image == pic } - 1)?.text
                            ?.takeIf { " × 夯 · " in it }
                        if (label != null) Text(label)
                        val tag = s.thresholds.singleOrNull { s.vocabulary[it] == label?.substringBefore(" × 夯 · ") }
                        if (d.usable && tag != null && state.tags[tag] == s.vocabulary[tag]) {
                            OutlinedButton(onClick = {
                                context.startActivity(Intent(context, TagThresholdActivity::class.java).putExtra("tag", tag.toLong()))
                            }) { Text("去调整「${s.vocabulary[tag]}」门槛图") }
                            Hint("打开当前样例，调整仅对新分析生效。这里和独立复查仍使用当时的图片。")
                        }
                    }
                    key(pic) { Picture(s.analysisUuid,pic) }
                    if (d.trusted && pic.label.matches(Regex("图[1-8]")) && pic.estimatedMs != null) {
                        OutlinedButton(enabled = !state.busy, onClick = { editingFrames = pic.estimatedMs }) {
                            Text("从原视频替换${pic.label}")
                        }
                        Hint("按本次估算时间重新取图，画面可能有偏差。保存整组后会覆盖本机已选时间点。")
                    }
                    if (d.usable) {
                        val original = pic.label.startsWith("图")
                        Choice(if (original) "选入追问或人工证据" else "选入追问",pic in selected,
                            if (original) "用于下次追问或本次纠正。勾选不会发送，独立复查始终使用全部原图。"
                            else "参考图只能附在追问里，不能作为本片的人工证据。") { selected = selected.flip(pic) }
                    }
                }
            }
            Section("复查、讨论与人工记录") {
                if (d.events.isEmpty()) Hint("还没有记录。可以直接往下追问，或自行补图纠正。")
                else Hint("点记录下的图号查看或收起当次附图。下面的勾选只影响下一次追问。")
            }
        }
        items(d.events,key = { it.id }) { e ->
            OutlinedCard(Modifier.fillMaxWidth(), colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("#${e.order} · ${when(e.kind) {
                        "diagnoses" -> if (e.state == "离线检查") "本地事实" else "定向复查"
                        "corrections" -> "人工纠正 · ${s.vocabulary[e.targets.firstOrNull()]} · ${if (e.learn) "允许学习" else "不供学习"}"
                        else -> if (e.agent) "Agent 讨论" else "手机组织讨论"
                    }} · ${e.state}")
                    Text("${e.createdUtc} · 用量 ${e.usage ?: "未知"}")
                    if (e.question.isNotBlank()) Text(e.question)
                    if (e.kind == "diagnoses") {
                        e.findings.entries.forEachIndexed { index, (id,v) ->
                            if (index > 0) HorizontalDivider(Modifier.padding(vertical = 6.dp), thickness = 2.dp,
                                color = MaterialTheme.colorScheme.surfaceVariant)
                            DiagnosticComparison(s.vocabulary[id] ?: id, s.focus[id] ?: s.localCheck(id),
                                v, offline = e.state == "离线检查")
                            if (v.startsWith("符合") && id !in s.result) Text("前后不一致，原因待核实")
                            val citations = Regex("R[0-9]+").findAll(v).map { it.value }.distinct()
                                .mapNotNull { key -> s.rules[key]?.let { "$key $it" } }.joinToString("\n")
                            if (citations.isNotBlank()) ExpandableText(citations, "引用条款")
                        }
                        if (e.answer.isNotEmpty()) Choice("下次引入此复查结论",reviewId == e.id,
                            "可选一份结论作为追问背景。切换到其他复查时会另开云端会话。") {
                            reviewId = if (reviewId == e.id) null else e.id
                        }
                    } else if (e.kind == "conversations") {
                        Text("事后讨论，引用需人工核实\n${e.answer}")
                        var expanded by remember { mutableStateOf(false) }
                        OutlinedButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起本轮资料" else "查看本轮发送的文字资料") }
                        if (expanded) Text(e.scope.ifBlank { "未附带本地文本资料" })
                        if (e.answer.isNotBlank() && !continuing) Choice("选作本地历史",e.id in history,
                            "追问时附上这轮问答文字，图片需另选。") { history = history.flip(e.id) }
                        if (e.answer.isEmpty() && e.id !in state.replies) {
                            Hint("只把原问题填入下方输入框。重新发送可能再次计费。")
                            OutlinedButton(onClick = { question = e.question; retry = e.id }) { Text("填入问题，重新预览") }
                        }
                    }
                    var eventPicture by remember { mutableStateOf<Attachment?>(null) }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        e.pictures.forEach { pic -> OutlinedButton(onClick = {
                            eventPicture = if (eventPicture == pic) null else pic
                        }) { Text(pic.label) } }
                    }
                    eventPicture?.let { key(it) { Picture(s.analysisUuid,it) } }
                    if (e.id in state.replies) {
                        Hint("已收到答复，重试写入手机不会再次请求 AI。")
                        Button(onClick = { vm.retryAnswer(e) }) { Text("仅重试保存答复") }
                    }
                }
            }
        }
        if (d.usable) item {
            Section("追问 · ${if (agent) "Agent 连续对话" else "手机组织"}") {
                Hint(if (state.excluded.isNotEmpty()) "这次分析包含已移除作品，追问只能本机预览。" else "可直接提问或在上方选图。追问需要联网，不会自动改标签。")
                if (prefs.getBoolean("agent",false)) Choice("本次改用手机组织",local,
                    "用你选的本地资料提问，不沿用云端对话。") { local = !local }
                if (agent && s.provider != "openai") Text("此服务不支持云端续问，可改用手机组织")
                if (agent && state.previous != null) Choice("另开会话",fresh,
                    "不续接旧对话。下方可重新选择资料，服务商仍可能保留旧内容。") { fresh = !fresh }
                if (continuing) {
                    val prior = d.events.filter { it.thread == state.previous?.thread }
                    Text("续问仅发新问题和新选图片。云端已有轮次 ${prior.map { it.order }}，图片 ${prior.flatMap { it.pictures }.map { it.label }}")
                } else {
                    Choice("带入所选标签的诊断摘要",summary,
                        if (targets.isEmpty()) "还没选标签。可在上方「本地检查」选择。" else "附上所选标签的本地判断和当次说明。") { summary = !summary }
                    Hint("想从空白开始？清除本轮摘要、复查结论、历史和已选图片，已保存记录不变。")
                    OutlinedButton(onClick = { history = emptyList(); summary = false; reviewId = null; selected = emptyList() }) { Text("不带入本地资料") }
                }
                Text("本轮附图 · " + selected.joinToString { it.label }.ifEmpty { "无" })
                OutlinedTextField(question,{ question = it },Modifier.fillMaxWidth(),label = { Text("输入问题") },
                    placeholder = { Text("例如，图2 中的穿搭符合哪条规则？") },
                    supportingText = { Text("讨论具体图片时，请先勾选图片。预览不会发送。") })
                Button(onClick = { vm.preview(question,targets,agent,continuing,selected,summary,
                    if (continuing) null else reviewId,history,retry) },
                    modifier = Modifier.fillMaxWidth(), enabled = !state.busy && question.isNotBlank() && (!agent || s.provider == "openai")) { Text("预览追问") }
            }
            Section("人工纠正 · 单选一个漏判标签") {
                Hint("确认只保存证据和理由。要补上正式标签，请回到原审核页新增并保存。")
                Text("已选原图 · " + selected.filter { it.label.startsWith("图") }.joinToString { it.label }.ifEmpty { "无" })
                Hint("可选。若原图没拍到关键细节，可在这里播放原视频选一张补图。补图只用于纠正，不会补发给 AI。")
                OutlinedButton(onClick = { picking = true },enabled = !state.busy) {
                    Text(if (state.extra == null) "从原视频选取补图" else "重新选取补图")
                }
                state.extra?.let { (pic, bytes) ->
                    key(pic) { Picture(s.analysisUuid,pic,bytes) }
                    Choice("加入此次纠正",extra,"取消勾选可只保留上方原图或文字理由。") { extra = !extra }
                }
                OutlinedTextField(reason,{ reason = it },Modifier.fillMaxWidth(),label = { Text("我的判定理由") },
                    placeholder = { Text("例如，图2 清楚展示了整套穿搭。") },
                    supportingText = { Text("必填。说明哪幅图、哪个细节支持你选的标签。理由会随案例保存，请勿填入隐私。") })
                Choice("允许供学习使用",learn,"审核结果一致后才可用于后续学习，勾选不会立即训练或修改规则。") { learn = !learn }
                if (targets.size == 1 && targets.first() in s.vocabulary) {
                    val tag = targets.first()
                    Button(onClick = { vm.correct(tag,reason,selected,extra,learn,false) },modifier = Modifier.fillMaxWidth(), enabled = reason.isNotBlank() && !state.busy) {
                        Text("确认漏判 · ${s.vocabulary[tag]}")
                    }
                    if (d.events.lastOrNull { it.kind == "corrections" && tag in it.targets }?.state == "确认") {
                        Hint("再次确认会更新本项判断。撤销会停止后续学习引用并断开续问，不会移除正式标签。")
                        OutlinedButton(onClick = { vm.correct(tag,"",emptyList(),false,false,true) }) { Text("撤销该项纠正") }
                    }
                } else Hint("请在顶部「本地检查」只选一个当次参评的标签，再确认漏判。")
            }
            Section("本机档案") {
                if (!d.protected) {
                    Hint("清理会永久删除本次快照、图片副本和问答，并断开云端续问。原视频、标签和云端留存不变。")
                    OutlinedButton(onClick = { if (clear) vm.clear(listOf(d.manifest)) else clear = true }, enabled = !state.busy) {
                        Text(if (clear) "确认清理 ${d.manifest.files.count { it.purpose == "image" }} 张图和记录" else "预览清理本案 · ${d.size/1024} KiB")
                    }
                    if (clear) OutlinedButton(onClick = { clear = false }) { Text("取消清理") }
                } else Text("人工案例受保护，撤销所有纠正后才可清理。")
            }
            Hint("离开此页时，未确认的草稿不会保存。")
        }
    }
}
