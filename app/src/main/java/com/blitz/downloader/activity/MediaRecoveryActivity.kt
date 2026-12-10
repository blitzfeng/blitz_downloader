package com.blitz.downloader.activity

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import coil.compose.AsyncImage
import com.blitz.downloader.data.LOCAL_FILE_PREFIX
import com.blitz.downloader.data.UnmatchedDeletion
import com.blitz.downloader.download.BatchDownloadCoordinator.fileNameAuthor
import com.blitz.downloader.data.db.*
import com.blitz.downloader.model.RecoveryDetail
import com.blitz.downloader.service.MediaRecoveryService
import com.blitz.downloader.service.MediaRecoveryService.Action
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitz.downloader.ui.RecoveryFloatingActionSetting
import com.blitz.downloader.ui.UnmatchedActions
import com.blitz.downloader.ui.UnmatchedDeleteButton
import com.blitz.downloader.ui.UnmatchedDeletionDialog
import com.blitz.downloader.viewmodel.MediaRecoveryViewModel

@Composable
private fun AuthorAliasPicker(oldName: String, previous: RecoveryAuthorAlias?, authors: List<RecoveryAuthor>,
                              enabled: Boolean, error: String, close: () -> Unit, choose: (RecoveryAuthor?) -> Unit) {
    var search by rememberSaveable(oldName) { mutableStateOf("") }
    val visible = remember(authors, search) {
        val query = search.trim()
        authors.filter { it.nickname.contains(query, ignoreCase = true) || it.secUserId.contains(query, ignoreCase = true) }
    }
    AlertDialog(onDismissRequest = { if (enabled) close() }, title = { Text("为「$oldName」关联作者") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(previous?.let { "当前关联 · ${it.nickname}" } ?: "请选择旧昵称对应的库内作者")
                previous?.secUserId?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                OutlinedTextField(value = search, onValueChange = { search = it }, singleLine = true,
                    label = { Text("搜索昵称或作者 ID") }, modifier = Modifier.fillMaxWidth())
                if (visible.isEmpty()) Text("没有找到库内作者")
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(visible) { author ->
                        Column(Modifier.fillMaxWidth().clickable(enabled = enabled) {
                            choose(author)
                        }.padding(vertical = 8.dp)) {
                            Text(author.nickname)
                            Text(author.secUserId.ifBlank { "仅昵称，可按作者恢复" }, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = close, enabled = enabled) { Text("关闭") } },
        dismissButton = { if (previous != null) TextButton(onClick = { choose(null) }, enabled = enabled) { Text("解除关联") } })
}

@Composable
private fun UnmatchedAuthorHeader(
    author: String, videos: Int, images: Int, alias: RecoveryAuthorAlias?, enabled: Boolean,
    linkAuthor: () -> Unit, openPosts: (RecoveryAuthorAlias) -> Unit, recover: () -> Unit,
) {
    val canLink = author.isNotBlank() && videos > 0
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().clickable(enabled = enabled && canLink, onClick = linkAuthor)
            .testTag("link-author-$author").padding(vertical = 6.dp)) {
            val heading = buildString {
                append(author.ifBlank { "作者未知" })
                if (videos > 0) append(" · 未匹配视频 $videos 个")
                if (images > 0) append(" · 未匹配图片 $images 张")
            }
            Text(heading, style = MaterialTheme.typography.titleSmall)
            if (canLink) {
                val label = when {
                    alias == null -> "关联库内作者"
                    alias.secUserId.isBlank() -> "已关联 · ${alias.nickname}（仅昵称，缺少作者 ID）"
                    else -> "已关联 · ${alias.nickname}"
                }
                Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (alias != null && alias.secUserId.isNotBlank()) {
                TextButton(onClick = { openPosts(alias) }, modifier = Modifier.testTag("author-posts-$author")) {
                    Text("查看 Posts")
                }
            }
            if (canLink) {
                TextButton(enabled = enabled, onClick = recover, modifier = Modifier.testTag("recover-author-$author")) {
                    Text("按作者恢复")
                }
            }
        }
    }
}

class MediaRecoveryActivity : AppCompatActivity() {
    private val vm by viewModels<MediaRecoveryViewModel>()
    private val readPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) vm.error.value = "可以改用系统目录选择器授权 bDouyin"
    }
    private val folder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::setGrant) }
    private val report = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { it?.let(vm::report) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.enableEdgeToEdge(window)
        setContent { BlitzTheme { RecoveryScreen() } }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable private fun RecoveryScreen() {
        val latest by vm.session.collectAsState()
        val past by vm.history.collectAsState(emptyList())
        val downloads by vm.downloads.collectAsState(0)
        val selected by vm.selected.collectAsState()
        val preview by vm.preview.collectAsState()
        val authorPlan by vm.authorPlan.collectAsState()
        val albumPlan by vm.albumPlan.collectAsState()
        val deletion by vm.deletion.collectAsState()
        val deletionError by vm.deletionError.collectAsState()
        val aliasPicker by vm.aliasPicker.collectAsState()
        val aliases by vm.authorAliases.collectAsState(emptyList())
        val aliasesByPrefix = remember(aliases) { aliases.associateBy { it.fileAuthor } }
        val busy by MediaRecoveryService.running.collectAsState()
        val preparing by vm.localBusy.collectAsState()
        val message by MediaRecoveryService.message.collectAsState()
        val writeSummary by MediaRecoveryService.writeSummary.collectAsState()
        val error by vm.error.collectAsState()
        val enabled = !busy && !preparing
        var tab by rememberSaveable { mutableIntStateOf(0) }
        var page by rememberSaveable { mutableIntStateOf(0) }
        var showHistory by rememberSaveable { mutableStateOf(false) }
        var usePrevious by rememberSaveable { mutableStateOf(false) }
        val previous by produceState<RecoverySession?>(null,latest) { value = vm.lastScan() }
        val session = if (usePrevious) previous else latest
        val id = session?.sessionId.orEmpty()
        val counts by remember(id) { vm.counts(id) }.collectAsState(0 to 0)
        val unmatched by key(id) { remember { vm.unmatchedCounts(id) }.collectAsState(initial = null) }
        val confirmed by key(id) { remember { vm.pendingConfirmed(id) }.collectAsState(emptyList()) }
        val groups = listOf(listOf("READY","CONFIRMED","APPLIED"),listOf("REVIEW","STALE"),
            listOf("REMOTE_ONLY"),listOf("REMOTE_UNAVAILABLE","AUTH_REQUIRED","RATE_LIMITED","INVALID_RESPONSE","NETWORK_ERROR","ID_MISMATCH"),listOf("EXCLUDED"))
        var byAuthor by rememberSaveable { mutableStateOf(true) }
        val rankedMode = !showHistory && tab == 2 && byAuthor
        val ranked by key(id,rankedMode) {
            remember { if (rankedMode) vm.rankedUnmatched(id) else kotlinx.coroutines.flow.flowOf(emptyList()) }
                .collectAsState(emptyList())
        }
        val unmatchedPageItems = unmatched?.let {
            if (byAuthor) it.localFiles + it.remoteWorks else maxOf(it.localFiles, it.remoteWorks)
        }
        LaunchedEffect(tab, unmatchedPageItems) {
            if (tab == 2 && unmatchedPageItems != null)
                page = page.coerceAtMost((unmatchedPageItems - 1).coerceAtLeast(0) / 50)
        }
        val start = (page * 50).coerceAtMost(ranked.size)
        val rankedPage = ranked.subList(start, (start + 50).coerceAtMost(ranked.size))
        val unlinkedAuthors = remember(ranked, aliasesByPrefix) {
            ranked.asSequence().filter { it.videos > 0 }.map { it.entry.author }.distinct()
                .count { fileNameAuthor(it) !in aliasesByPrefix }
        }
        val rows by remember(id,tab,page,rankedMode) { if (rankedMode) kotlinx.coroutines.flow.flowOf(emptyList()) else vm.page(id,groups[tab],page*50) }.collectAsState(emptyList())
        val files by remember(id,page,tab,rankedMode) { if (tab == 2 && !rankedMode) vm.unbound(id,page*50) else kotlinx.coroutines.flow.flowOf(emptyList()) }.collectAsState(emptyList())
        val failures by remember(id,page) { vm.errors(id,page*50) }.collectAsState(emptyList())
        var detail by remember { mutableStateOf<RecoveryCandidate?>(null) }
        var bind by remember { mutableStateOf<String?>(null) }
        var historyBatch by remember { mutableStateOf<RecoveryBatch?>(null) }
        var bulk by remember { mutableStateOf<List<RecoveryCandidate>>(emptyList()) }
        LaunchedEffect(id) { page = 0; vm.selected.value = emptyList(); vm.preview.value = null }
        Scaffold(topBar = { TopAppBar(title = { Text(if (showHistory) "恢复历史" else "恢复失联记录") },
            navigationIcon = { TextButton(onClick = { if (showHistory) showHistory = false else finish() }) { Text("返回") } },
            actions = { TextButton(onClick = { showHistory = !showHistory }) { Text(if (showHistory) "概况" else "历史") } }) }) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding),contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showHistory) {
                    item { OutlinedButton(onClick = { report.launch("media-recovery.json") }) { Text("导出恢复报告") } }
                    if (past.isEmpty()) item { Text("尚无写回批次") }
                    items(past, key = { it.batchId }) { b -> OutlinedButton(onClick = { historyBatch = b }) {
                        Text("子批次 ${b.part} · ${label(b.state)} · 新增 ${b.inserted} · 跳过 ${b.skipped}") } }
                } else {
                    item { Text("当前下载记录 $downloads 条 · 已恢复 ${past.sumOf { it.inserted }} 条",style = MaterialTheme.typography.titleMedium) }
                    item { Text("恢复保护已开启，自动备份与过期清理已暂停。") }
                    item { Text("已扫描 ${session?.fileCount ?: 0} 个文件 · ${counts.first} 个作品 ID · ${counts.second} 个有效详情 · ${confirmed.size} 个已确认关联") }
                    unmatched?.let { remaining -> item {
                        Text("未匹配共 ${remaining.localFiles + remaining.remoteWorks} 项 · 本地文件 ${remaining.localFiles} 个 · 仅远端作品 ${remaining.remoteWorks} 个")
                    } }
                    if (confirmed.isNotEmpty()) item {
                        Button(enabled = enabled, onClick = { vm.writeConfirmed(id, confirmed) }) {
                            Text("写入全部已确认（${confirmed.size}）")
                        }
                    }
                    item { RecoveryFloatingActionSetting() }
                    session?.let { item { Text("第 ${it.generation} 次扫描 · ${label(it.state)}  ${it.errorCode}") } }
                    if (session?.stage == "SCAN" && previous != null && !busy) item {
                        TextButton(onClick = { usePrevious = true }) { Text("查看上一次完整扫描") }
                    }
                    item { Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (android.os.Build.VERSION.SDK_INT < 29 && !vm.repo.access.canUseFile()) {
                            OutlinedButton(enabled = enabled,onClick = {
                                readPermission.launch(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                            }) { Text("允许读取媒体") }
                        }
                        OutlinedButton(enabled = enabled,onClick = { folder.launch(null) }) { Text("授权 bDouyin 目录") }
                        OutlinedButton(enabled = enabled,onClick = { usePrevious = false; vm.start(Action.SCAN,id) }) { Text("扫描本地文件") }
                    } }
                    if (id.isNotEmpty() && session?.stage != "SCAN") item { Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = enabled,onClick = { vm.start(Action.QUERY,id) }) { Text("查询 / 继续") }
                        TextButton(enabled = enabled,onClick = { vm.start(Action.MATCH,id) }) { Text("匹配已有详情") }
                    } }
                    if (busy || preparing) item {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (busy) TextButton(onClick = vm::pause) { Text("暂停任务") }
                    }
                    if (message.isNotBlank() || error.isNotBlank()) item { Text(error.ifBlank { message },color = MaterialTheme.colorScheme.error) }
                    else if (writeSummary.isNotBlank()) item { Text(writeSummary) }
                    if (id.isNotEmpty() && session?.stage != "SCAN") {
                        item { Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("可确认","需复核","未匹配","请求异常","已排除").forEachIndexed { i,title ->
                                FilterChip(selected = tab == i,onClick = { tab = i; page = 0 },label = { Text(title) })
                            }
                        } }
                        if (tab == 0) item { Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(enabled = enabled && rows.any { it.state == "READY" },onClick = { bulk = rows.filter { it.state == "READY" } }) { Text("确认本页建议") }
                            Button(enabled = enabled && selected.isNotEmpty(),onClick = vm::prepare) { Text("预览写回（${selected.size}）") }
                        } }
                        if (tab == 2) item {
                            if (byAuthor) Text("待关联库内作者 $unlinkedAuthors 位")
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(selected = byAuthor, onClick = { byAuthor = true; page = 0 },
                                    label = { Text("作者视频数 ↓") })
                                FilterChip(selected = !byAuthor, onClick = { byAuthor = false; page = 0 },
                                    label = { Text("原顺序") })
                            }
                        }
                        if (rankedMode) {
                            rankedPage.forEachIndexed { i, rankedRow ->
                                val entry = rankedRow.entry
                                if (i == 0 || rankedPage[i - 1].entry.author != entry.author) item {
                                    val author = entry.author
                                    val alias = if (author.isBlank()) null else aliasesByPrefix[fileNameAuthor(author)]
                                    UnmatchedAuthorHeader(author, rankedRow.videos, rankedRow.images, alias, enabled,
                                        linkAuthor = { vm.error.value = ""; vm.aliasPicker.value = author },
                                        openPosts = { target -> startActivity(RecoveryAuthorPostsActivity.intentFor(
                                            this@MediaRecoveryActivity, target.secUserId, target.nickname)) },
                                        recover = { vm.previewAuthor(id, author) })
                                }
                                item(key = entry.key) {
                                    val file = entry.file
                                    if (file != null) UnmatchedLocalFile(id, file.logicalPath, file.kind, enabled) { bind = it }
                                    else entry.remote?.let { c -> UnmatchedActions("查看作品 · ${c.awemeId}",
                                        c.awemeId, enabled, { detail = c }, { vm.deletion.value = UnmatchedDeletion.Remote(c) }) }
                                }
                            }
                        }
                        if (!rankedMode) items(rows,key = { it.awemeId + "|" + it.groupKey }) { c ->
                            val name = remember(c) { vm.inputs(c)?.main?.substringAfterLast('/') ?: c.awemeId }
                            ListItem(modifier = Modifier.testTag("candidate-" + c.groupKey), headlineContent = { Text(name,maxLines = 2,overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                                supportingContent = { Text("${label(c.state)} · ${reviewReason(c)}") },
                                trailingContent = { Row {
                                    if (c.state == "CONFIRMED") Checkbox(c in selected,{ vm.toggle(c) },modifier = Modifier.testTag("write-select-" + c.awemeId),enabled = enabled)
                                    TextButton(onClick = { detail = c }, modifier = Modifier.testTag("view-" + c.awemeId)) { Text("查看") }
                                    if (c.state == "REMOTE_ONLY") UnmatchedDeleteButton(c.awemeId, enabled) {
                                        vm.deletion.value = UnmatchedDeletion.Remote(c)
                                    }
                                } })
                        }
                        if (tab == 2 && !rankedMode) items(files,key = { it.logicalPath }) { f ->
                            UnmatchedLocalFile(id, f.logicalPath, f.kind, enabled) { bind = it }
                        }
                        if (tab == 3) items(failures,key = { it.awemeId }) { w -> Text("${w.awemeId} · ${label(w.state)} · HTTP ${w.httpCode} · ${w.elapsedMs} ms") }
                        item { Row {
                            TextButton(enabled = page > 0,onClick = { page-- }) { Text("上一页") }
                            Text("第 ${page+1} 页")
                            TextButton(enabled = if (tab == 2) (page + 1) * 50 < (unmatchedPageItems ?: 0)
                                else rows.size == 50 || tab == 3 && failures.size == 50,onClick = { page++ }) { Text("下一页") }
                        } }
                    }
                }
            }
        }
        deletion?.takeIf { it.session == id }?.let { plan ->
            UnmatchedDeletionDialog(plan, enabled, preview = ::previewLocalFile,
                cancel = { vm.deletion.value = null }, confirm = { vm.confirmDeletion(plan) })
        }
        deletionError?.let { message ->
            AlertDialog(onDismissRequest = { vm.deletionError.value = null }, title = { Text("删除未完成") },
                text = { Text(message) }, confirmButton = { TextButton(onClick = { vm.deletionError.value = null }) { Text("关闭") } })
        }
        aliasPicker?.let { oldName ->
            val authors by vm.authorDirectory.collectAsState(emptyList())
            val previous = aliasesByPrefix[fileNameAuthor(oldName)]
            AuthorAliasPicker(oldName, previous, authors, enabled, error,
                close = { vm.aliasPicker.value = null },
                choose = { vm.chooseAuthor(id, oldName, previous, it) })
        }
        authorPlan?.takeIf { it.session == id }?.let { plan ->
            AlertDialog(onDismissRequest = { vm.authorPlan.value = null },
                title = { Text("恢复「${plan.author}」的本地视频") },
                text = {
                    LazyColumn(Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            Text("共 ${plan.videos.size} 个视频，将按文件修改时间排序。")
                            if (plan.displayAuthor != plan.author) Text("写入作者 · ${plan.displayAuthor}")
                            Text("作者 ID · " + plan.authorId.ifBlank { "未知" })
                            if (plan.skipped > 0) Text("已跳过 ${plan.skipped} 个已有关联或无法读取的文件。")
                        }
                        items(plan.videos, key = { it.path }) { video ->
                            Column {
                                Text(video.path.substringAfterLast('/'))
                                Text(video.cover?.let { "封面 · " + it.substringAfterLast('/') } ?: "仅恢复视频",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                },
                confirmButton = { Button(enabled = enabled && plan.videos.isNotEmpty(),
                    onClick = { vm.confirmAuthor(plan) }) { Text("确认写入（${plan.videos.size}）") } },
                dismissButton = { TextButton(onClick = { vm.authorPlan.value = null }) { Text("取消") } })
        }
        detail?.let { c -> CandidateDialog(c,enabled,{ detail = null }) }
        albumPlan?.takeIf { it.session == id }?.let { plan ->
            val members = plan.inputs.members
            val live = members.count { it.endsWith(".mp4", true) }
            AlertDialog(onDismissRequest = { vm.albumPlan.value = null }, title = { Text("恢复这组图片？") },
                text = {
                    LazyColumn(Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        item {
                            Text(plan.title)
                            Text("作者 · " + plan.author.nickname.ifBlank { "未知" })
                            Text("${members.size - live} 张图片 · ${live} 个实况视频，将写入为一条图集。")
                            TextButton(onClick = {
                                startActivity(Intent(this@MediaRecoveryActivity, ImageViewerActivity::class.java)
                                    .putExtra(ImageViewerActivity.EXTRA_FILE_PATH, plan.inputs.main)
                                    .putStringArrayListExtra(ImageViewerActivity.EXTRA_MEMBERS, ArrayList(members)))
                            }) { Text("预览整组图片") }
                        }
                        items(members, key = { it }) { path ->
                            val name = path.substringAfterLast('/')
                            Text(if (path == plan.inputs.main) "封面 · $name" else name)
                        }
                    }
                },
                confirmButton = { Button(enabled = enabled, onClick = { vm.confirmAlbum(plan) }) { Text("备份并恢复图集") } },
                dismissButton = { TextButton(onClick = { vm.albumPlan.value = null }) { Text("取消") } })
        }
        bind?.let { file ->
            var input by remember(file) { mutableStateOf("") }
            AlertDialog(onDismissRequest = { bind = null },title = { Text("补充作品") },text = {
                Column { Text(file); OutlinedTextField(input,{input=it},label={Text("作品 ID 或抖音作品链接")}) }
            },confirmButton = { TextButton(onClick = { vm.attach(id,file,input); bind=null }) { Text("关联并等待查询") } },
                dismissButton = { TextButton(onClick = { bind=null }) { Text("取消") } })
        }
        if (bulk.isNotEmpty()) AlertDialog(onDismissRequest = { bulk=emptyList() },title = { Text("确认本页 ${bulk.size} 个对应关系？") },
            text = { Text(bulk.joinToString("\n") { it.groupKey.substringAfterLast('/') },Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { vm.confirmReady(bulk);bulk=emptyList() }) { Text("确认关联") } },
            dismissButton = { TextButton(onClick = { bulk=emptyList() }) { Text("取消") } })
        preview?.let { p ->
            AlertDialog(onDismissRequest = { vm.preview.value=null },title = { Text("确认备份并写回？") },
                text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("预计新增 ${p.expectedNew}，已存在 ${p.rows.size-p.expectedNew}。共 ${p.parts.size} 批，每批数据库约 ${p.dbBytes/1024} KiB。")
                    Text("全部子批次预计最多约 ${p.dbBytes * p.parts.size / 1024} KiB 备份空间。")
                    Text("独立备份：Download/bDouyin/recovery-backups/${p.operation}")
                    Text("原下载时间、观看、导出及标签编辑历史未知。")
                    p.rows.forEach { row ->
                        val video = vm.repo.gson.fromJson(row.payloadJson, DownloadedVideoEntity::class.java)
                        if (!row.awemeId.startsWith(LOCAL_FILE_PREFIX)) Text(row.awemeId)
                        Text("${video.filePath}\n封面：${video.coverPath.ifBlank { "无" }}")
                    }
                } },
                confirmButton={ Button(onClick={vm.writePreview(p)}) {Text("备份并新增")} },
                dismissButton={TextButton(onClick={vm.preview.value=null}){Text("取消")}})
        }
        historyBatch?.let { b ->
            val entries by produceState<List<RecoveryBatchItem>>(emptyList(),b) { value = vm.batchItems(b.batchId) }
            AlertDialog(onDismissRequest={historyBatch=null},title={Text("子批次 ${b.part} · ${label(b.state)}")},text={
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(b.backupLocator.ifBlank { "尚无已验证备份" }); Text(b.errorCode)
                    Text("计划 ${entries.size} · 新增 ${b.inserted} · 已存在 ${b.skipped}")
                    Text("过期 ${entries.count { it.state == "STALE" }} · 失败 ${entries.count { it.state == "FAILED" }} · 未处理 ${entries.count { it.state == "PENDING" }}")
                    entries.forEach { Text("${recoveryItemName(it.awemeId, it.groupKey)} · ${label(it.state)}") }
                }
            },confirmButton={TextButton(onClick={historyBatch=null}){Text("关闭")}})
        }
    }

    @Composable
    private fun UnmatchedLocalFile(session: String, path: String, kind: String, enabled: Boolean, attach: (String) -> Unit) {
        val action = if (kind == "VIDEO") "播放视频" else "查看图片"
        Column {
            UnmatchedActions("$action · ${path.substringAfterLast('/')}", path, enabled,
                open = { previewLocalFile(kind, path) },
                delete = { vm.previewFileDeletion(session, path) },
                attach = { attach(path) })
            if (kind == "IMAGE") TextButton(enabled = enabled, onClick = { vm.previewAlbum(session, path) },
                modifier = Modifier.testTag("recover-album-$path")) { Text("恢复图集") }
        }
    }

    private fun previewLocalFile(kind: String, path: String) {
        val intent = if (kind == "VIDEO") VideoPlayerActivity.createFileIntent(this, path)
        else Intent(this, ImageViewerActivity::class.java)
            .putExtra(ImageViewerActivity.EXTRA_FILE_PATH, path)
            .putStringArrayListExtra(ImageViewerActivity.EXTRA_MEMBERS, arrayListOf(path))
        startActivity(intent)
    }

    @Composable private fun CandidateDialog(c: RecoveryCandidate, enabled: Boolean, close: ()->Unit) {
        val inputs = remember(c) { vm.inputs(c) }
        var selection by remember(c) { mutableStateOf(inputs) }
        var chooseFile by remember(c) { mutableStateOf(false) }
        var filePage by rememberSaveable(c.awemeId) { mutableIntStateOf(0) }
        val work by produceState<RecoveryDetail?>(null,c) { value = vm.detail(c) }
        AlertDialog(onDismissRequest = close,title = { Text(recoveryItemName(c.awemeId, c.groupKey)) },text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                work?.let { Text(it.author);Text(it.description) }
                Text(c.method + " · " + reviewReason(c))
                if (inputs == null) {
                    TextButton(onClick = { chooseFile = true }) { Text("选择本地文件") }
                    if (chooseFile) {
                        val files by remember(c.sessionId,filePage) { vm.unbound(c.sessionId,filePage*50) }.collectAsState(emptyList())
                        files.forEach { f -> TextButton(enabled = enabled,onClick = {
                            vm.attach(c.sessionId,f.logicalPath,c.awemeId); close()
                        }) { Text(f.logicalPath.substringAfterLast('/')) } }
                        Row {
                            TextButton(enabled = filePage > 0,onClick = { filePage-- }) { Text("上一页") }
                            TextButton(enabled = files.size == 50,onClick = { filePage++ }) { Text("下一页") }
                        }
                    }
                }
                if (inputs != null) {
                    Text(inputs.main)
                    if (work?.mediaType == "image" && inputs.members.size > 1) {
                        Text("勾选图集成员，圆点指定主图")
                        val chosen = selection ?: inputs
                        inputs.members.forEach { path ->
                            Row {
                                Checkbox(path in chosen.members,{ keep ->
                                    val members = inputs.members.filter { if (it == path) keep else it in chosen.members }
                                    val first = members.firstOrNull { !it.endsWith(".mp4",true) }
                                    if (first != null) {
                                        val main = chosen.main.takeIf { it in members } ?: first
                                        selection = chosen.copy(members = members,main = main,cover = main)
                                    }
                                })
                                if (!path.endsWith(".mp4",true)) RadioButton(path == chosen.main,{
                                    selection = chosen.copy(main = path,cover = path,members = inputs.members.filter { it == path || it in chosen.members })
                                })
                                Text(path.substringAfterLast('/'))
                            }
                        }
                    }
                    inputs.coverOptions?.let { options ->
                        Text("关联封面")
                        (listOf<String?>(null) + options).forEach { path ->
                            Row {
                                RadioButton(selected = selection?.cover == path, onClick = { selection = selection?.copy(cover = path) })
                                Text(path?.substringAfterLast('/') ?: "仅恢复视频")
                            }
                            if (path != null) {
                                val model = if (vm.repo.access.canUseFile()) vm.repo.access.local(path) else vm.repo.access.tree?.let { vm.repo.access.uri(path) }
                                AsyncImage(model, path.substringAfterLast('/'), Modifier.fillMaxWidth().height(96.dp))
                            }
                        }
                    }
                    (listOfNotNull(inputs.cover.takeIf { inputs.coverOptions == null }) + inputs.evidence).distinct().forEach { path ->
                        val model = remember(path) { if (vm.repo.access.canUseFile()) vm.repo.access.local(path)
                            else runCatching { vm.repo.access.uri(path) }.getOrNull() }
                        AsyncImage(model, path.substringAfterLast('/'),Modifier.fillMaxWidth().height(128.dp))
                    }
                    if (work?.mediaType == "image") TextButton(onClick = {
                        startActivity(Intent(this@MediaRecoveryActivity,ImageViewerActivity::class.java)
                            .putExtra(ImageViewerActivity.EXTRA_FILE_PATH,selection?.main ?: inputs.main)
                            .putStringArrayListExtra(ImageViewerActivity.EXTRA_MEMBERS,ArrayList(selection?.members ?: inputs.members)))
                    }) { Text("预览本地图集") }
                    if (work?.mediaType == "video") TextButton(onClick = {
                        startActivity(VideoPlayerActivity.createFileIntent(this@MediaRecoveryActivity,inputs.main))
                    }) { Text("预览本地视频") }
                }
            }
        },confirmButton = {
            val chosen = selection
            if (chosen != null && c.state in listOf("READY","REVIEW","STALE","EXCLUDED")) {
                Button(enabled = enabled, onClick = { if (vm.confirmAndWrite(c,chosen)) close() }) { Text("确认并写入") }
            }
        }, dismissButton = { Row {
                if (c.state in listOf("CONFIRMED","READY","REVIEW","STALE")) TextButton(enabled = enabled,onClick={vm.exclude(c);close()}){Text("排除")}
                TextButton(onClick=close){Text("关闭")}
            } })
    }
    private fun reviewReason(c: RecoveryCandidate): String = when (c.state) {
        "CONFIRMED" -> "已选定本地文件，待备份写回"
        "APPLIED", "ALREADY_PRESENT" -> "下载记录已存在"
        "EXCLUDED" -> "此候选已人工排除"
        "STALE" -> if (c.reason.contains("画面证据不足")) "旧确认已失效，请重新核对所选文件" else c.reason
        else -> if (c.method.startsWith("列表 · ") && c.reason.contains("画面证据不足"))
            "旧版匹配结果，可重新提交包含此作品的列表页" else c.reason
    }

    private fun recoveryItemName(id: String, path: String) =
        if (id.startsWith(LOCAL_FILE_PREFIX)) path.substringAfterLast('/') else id

    private fun label(state:String):String = when(state) {
        "SCANNING" -> "正在扫描"; "SCANNED" -> "已扫描"; "FETCHING" -> "正在查询"; "MATCHING" -> "正在匹配"
        "AUTH_REQUIRED" -> "请检查登录状态或接口访问权限"; "RATE_LIMITED" -> "接口限流，稍后继续"
        "INTERRUPTED","PAUSED" -> "已暂停"; "NEEDS_PERMISSION" -> "需要目录授权"; "READY" -> "建议关联，待确认"
        "REVIEW" -> "需复核"; "REVIEW_READY" -> "可复核"; "CONFIRMED" -> "已确认"; "STALE" -> "已过期"
        "EXCLUDED" -> "已排除"; "REMOTE_ONLY" -> "只有远端详情"; "FAILED" -> "失败"; "PLANNED" -> "已预览"
        "COMMITTED" -> "已提交"; "PENDING" -> "未处理"; "APPLIED","SUCCEEDED" -> "已新增"
        "SKIPPED_EXISTING","ALREADY_PRESENT" -> "已存在"; "NETWORK_ERROR" -> "网络错误"; "INVALID_RESPONSE" -> "无效响应"
        "REMOTE_UNAVAILABLE" -> "远端不可访问"; "ID_MISMATCH" -> "作品 ID 不符"; "BACKING_UP" -> "正在备份"; "BACKUP_VERIFIED" -> "备份已校验"
        else -> state
    }
}
