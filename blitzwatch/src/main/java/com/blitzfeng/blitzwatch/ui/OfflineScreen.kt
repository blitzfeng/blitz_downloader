package com.blitzfeng.blitzwatch.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.playback.Selection
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsSwitchRow
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.catch

private enum class Page(val label: String) {
    GRID("离线视频"), ADD("添加视频"), MANAGE("管理离线视频"), TASKS("下载任务"), AUTO("自动离线");

    val parent get() = when (this) {
        GRID -> null
        AUTO -> TASKS
        else -> GRID
    }
}

@Composable
internal fun OfflineScreen(
    car: Boolean, covers: CoverLoader, highlighted: String?, storage: () -> Unit, play: (Selection) -> Unit, exit: () -> Unit,
) {
    val repo = LocalRepository.current
    val state = LocalOffline.current
    val access = state.access
    if (repo == null || access == null) {
        BackHandler(onBack = exit)
        Text("正在读取本机任务…")
        return
    }
    key(access) {
        var page by rememberSaveable { mutableStateOf(Page.GRID) }
        val grid = rememberLazyGridState()
        val owner = rememberCoroutineScope()
        var feedback by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        fun back() {
            feedback = null
            val target = page.parent
            if (target == null) exit() else page = target
        }
        BackHandler { if (!busy) back() }
        val run: Operation = { message, destination, action ->
            if (!busy) {
                busy = true
                owner.launch {
                    try {
                        action()
                        if (destination != null) page = destination
                        feedback = message
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        feedback = "内容已变化或操作失败，请返回后重新选择"
                    } finally {
                        busy = false
                    }
                }
            }
        }
        val loaded by remember(repo, access) {
            repo.cards(access).catch { feedback = "读取离线视频失败" }
        }.collectAsState(initial = null)
        val cards = loaded.orEmpty()
        var anchor by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(page, loaded) {
            val id = anchor ?: return@LaunchedEffect
            if (loaded == null || page != Page.GRID) return@LaunchedEffect
            val index = cards.indexOfFirst { it.videoId == id }
            if (index >= 0 && grid.layoutInfo.visibleItemsInfo.none { it.key == id }) grid.scrollToItem(index + 1)
            anchor = null
        }
        Column(Modifier.fillMaxSize().padding(horizontal = BlitzSpacing.content)) {
            LaunchedEffect(page) {
                if (page == Page.ADD || page == Page.AUTO || page == Page.MANAGE) feedback = null
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (page != Page.GRID) IconButton(::back, enabled = !busy) {
                    Icon(painterResource(R.drawable.ic_back), if (page.parent == Page.TASKS) "返回下载任务" else "返回离线页")
                }
                Text(page.label, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                when (page) {
                    Page.GRID -> TextButton({ page = Page.MANAGE }) { Text("管理") }
                    Page.TASKS -> TextButton({ page = Page.AUTO }) { Text("自动离线") }
                    else -> Unit
                }
            }
            (state.problem ?: feedback)?.let {
                Text(it, Modifier.clickable { feedback = null }, style = MaterialTheme.typography.bodySmall)
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            when (page) {
                Page.GRID -> {
                    BoxWithConstraints(Modifier.weight(1f)) {
                        val columns = (maxWidth / (144.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)))
                            .toInt().coerceIn(1, if (car) 3 else 2)
                        val ratio = cardRatio(car, maxWidth > maxHeight * 1.5f)
                        if (loaded != null) LazyVerticalGrid(GridCells.Fixed(columns), Modifier.fillMaxSize().testTag("offline-grid"), grid,
                            horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap),
                            verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
                            item(span = { GridItemSpan(maxLineSpan) }) { Overview(repo, covers, storage) }
                            if (cards.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                                Text("暂无离线视频，可从全部短视频或播放列表添加")
                            }
                            items(cards, key = { it.videoId }) { card ->
                                val file = state.files[card.videoId] ?: return@items
                                VideoCard(car, ratio, card, access.revision, covers, card.videoId == highlighted,
                                    badge = capacity(file.asset.size)) { id ->
                                    anchor = id
                                    play(Selection(access.revision, access.session, VideoQuery(), id,
                                        offlineIds = cards.map { it.videoId }))
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(vertical = BlitzSpacing.inline),
                        horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                        FilledTonalButton({ page = Page.TASKS }, Modifier.weight(1f).heightIn(min = BlitzSpacing.touchTarget)) { Text("下载任务") }
                        Button({ page = Page.ADD }, Modifier.weight(1f).heightIn(min = BlitzSpacing.touchTarget)) { Text("添加视频") }
                    }
                }
                Page.TASKS -> Tasks(repo, access, state, covers, run)
                Page.MANAGE -> Manage(repo, access, state, cards, covers, run)
                Page.ADD, Page.AUTO -> key(page) {
                    val observed by remember { repo.binding(access) }.collectAsState(initial = null)
                    val binding = observed ?: ListBinding()
                    if (page == Page.AUTO && binding.isolated) {
                        LaunchedEffect(Unit) { page = Page.TASKS }
                    } else key(binding) {
                        val lists by produceState<List<Playlist>?>(null) {
                            runCatching { repo.lists(access) }.onSuccess { value = it }.onFailure { feedback = "读取列表失败" }
                        }
                        lists?.let {
                            if (page == Page.ADD) Add(repo, access, it, covers, run)
                            else Auto(repo, access, it, run)
                        }
                    }
                }
            }
        }
    }
}

private typealias Operation = (String?, Page?, suspend () -> Unit) -> Unit

@Composable
private fun Overview(repo: OfflineRepository, covers: CoverLoader, storage: () -> Unit) {
    val offline = LocalOffline.current
    val summary by produceState("正在统计…", offline.completeBytes, offline.tasks.size, offline.pendingBytes) {
        while (true) {
            value = withContext(Dispatchers.IO) {
                val usage = runCatching { repo.usage() }.getOrNull()
                val images = runCatching { covers.diskBytes() }.getOrNull()
                "离线视频 ${capacity(usage?.complete)} · 未完成 ${capacity(usage?.partial)}\n" +
                    "播放缓存 ${capacity(repo.space().used)} · 封面缓存 ${capacity(images)}"
            }
            delay(2000)
        }
    }
    Surface(onClick = storage, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(BlitzSpacing.content)) {
            Text("空间管理", color = MaterialTheme.colorScheme.primary)
            Text("本机所有库 · $summary", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Choice(title: String, detail: String, checked: Boolean, change: (Boolean) -> Unit, image: @Composable () -> Unit) {
    Surface(shape = MaterialTheme.shapes.medium, color = if (checked) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surface) {
        Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = change)
            .padding(BlitzSpacing.inline), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
            Checkbox(checked, null)
            image()
            Column(Modifier.weight(1f)) {
                Text(title, maxLines = 2, style = MaterialTheme.typography.titleMedium)
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun ColumnScope.Add(repo: OfflineRepository, access: Access, lists: List<Playlist>, covers: CoverLoader, run: Operation) {
    var source by remember { mutableStateOf<Playlist?>(null) }
    var choosing by remember { mutableStateOf(false) }
    TextButton({ choosing = true }) { Text("来源 · ${source?.name ?: "全部短视频"} ▾", maxLines = 1) }
    if (choosing) WatchSheet("选择来源", { choosing = false }) {
        LazyColumn {
            items(listOf(null) + lists) { list ->
                TextButton({ source = list; choosing = false }, Modifier.fillMaxWidth()) { Text(list?.name ?: "全部短视频") }
            }
        }
    }
    key(source) {
        val result by produceState<Result<DownloadPreview>?>(null) { value = runCatching { repo.preview(access, source) } }
        val preview = result?.getOrNull()
        if (preview == null) {
            Text(if (result == null) "正在统计…" else "来源已变化，请返回重新选择")
        } else {
            var ids by remember { mutableStateOf(emptySet<String>()) }
            val selected = remember(ids) { preview.select(ids) }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                item {
                    TextButton({ ids = if (ids.size == preview.rows.size) emptySet() else preview.rows.map { it.asset.videoId }.toSet() }) {
                        Text(if (ids.isNotEmpty() && ids.size == preview.rows.size) "取消全选" else "全选")
                    }
                    Text("已跳过已有副本、任务及失效项。手动下载将解除对应排除。", style = MaterialTheme.typography.bodySmall)
                }
                items(preview.rows, key = { it.asset.videoId }) { row ->
                    val id = row.asset.videoId
                    Choice(row.title.ifBlank { id }, "${row.author} · ${capacity(row.asset.size)}", id in ids,
                        { ids = if (it) ids + id else ids - id }) { Thumbnail(row.cover, access.revision, covers) }
                }
            }
            Button({ run("已加入下载任务", Page.TASKS) { repo.submit(selected) } }, Modifier.fillMaxWidth(), enabled = ids.isNotEmpty()) {
                Text("下载 ${ids.size} 条 · ${capacity(selected.bytes)}")
            }
        }
    }
}

@Composable
private fun ColumnScope.Auto(repo: OfflineRepository, access: Access, lists: List<Playlist>, run: Operation) {
    var ids by remember { mutableStateOf(lists.filter { it.autoOffline }.map { it.playlistId }.toSet()) }
    LazyColumn(Modifier.weight(1f)) {
        item { Text("仅本机生效，联网且空间充足时自动下载。关闭后保留已有副本。") }
        if (lists.isEmpty()) item { Text("暂无播放列表") }
        items(lists, key = { it.playlistId }) { list ->
            val id = list.playlistId
            SettingsSwitchRow(list.name, "", id in ids, onCheckedChange = { ids = if (it) ids + id else ids - id })
        }
    }
    Button({ run("已保存本机自动离线设置", Page.TASKS) { repo.automatic(access, lists, ids) } },
        Modifier.fillMaxWidth(), enabled = lists.isNotEmpty()) { Text("保存") }
}

@Composable
private fun ConfirmRemoval(title: String, detail: String, label: String, close: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(title) },
        text = { Text(detail, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(confirm) { Text(label, color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(close) { Text("返回") } })
}

@Composable
private fun ColumnScope.Tasks(repo: OfflineRepository, access: Access, state: OfflineState, covers: CoverLoader, run: Operation) {
    val cards by produceState(emptyMap<String, HomeVideo>(), state.tasks.keys) {
        value = runCatching { repo.taskCards(access, state.tasks.keys) }.getOrDefault(emptyMap())
    }
    val tasks = state.tasks.values.toList()
    var cancel by remember { mutableStateOf(emptyList<DownloadTask>()) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    fun action(rows: List<DownloadTask>, cmd: TaskAction) {
        if (cmd == TaskAction.CANCEL) cancel = rows
        else run(null, null) { repo.control(access, rows, cmd) }
    }
    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
        item {
            Text("${tasks.size} 条 · 还需下载 ${capacity(tasks.sumOf { it.asset.size - it.written })}")
            FlowRow {
                for ((cmd, label) in TaskAction.entries.zip(listOf("全部暂停", "全部继续", "重试失败项", "取消选中"))) {
                    val rows = tasks.filter { cmd.accepts(it.status) && (cmd != TaskAction.CANCEL || it.token in selected) }
                    TextButton({ action(rows, cmd) }, enabled = rows.isNotEmpty()) { Text(label) }
                }
            }
        }
        items(tasks, key = { it.token }) { task ->
            Surface(shape = MaterialTheme.shapes.medium) {
                Column(Modifier.fillMaxWidth().padding(BlitzSpacing.cardGap)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(task.token in selected, { selected = if (it) selected + task.token else selected - task.token })
                        val card = cards[task.asset.videoId]
                        Thumbnail(card, access.revision, covers)
                        Text(card?.description?.ifBlank { null } ?: task.asset.videoId,
                            Modifier.weight(1f).padding(start = BlitzSpacing.inline), maxLines = 2,
                            style = MaterialTheme.typography.titleMedium)
                    }
                    Text((if (task.manual) "手动" else "列表自动") + " · " + task.status.label + (task.error?.let { " · $it" } ?: ""))
                    LinearProgressIndicator({ task.written.toFloat() / task.asset.size }, Modifier.fillMaxWidth())
                    Text("${capacity(task.written)} / ${capacity(task.asset.size)} · 还需下载 ${capacity(task.asset.size - task.written)}",
                        style = MaterialTheme.typography.bodySmall)
                    FlowRow {
                        for (cmd in TaskAction.entries.filter { it.accepts(task.status) }) {
                            TextButton({ action(listOf(task), cmd) }) { Text(cmd.title) }
                        }
                    }
                }
            }
        }
    }
    if (cancel.isNotEmpty()) {
        val rows = cancel
        ConfirmRemoval("取消 ${rows.size} 条下载？", "将清理本机部分文件 ${capacity(rows.sumOf { it.written })}，保留完整副本和其他任务。",
            "确认取消", { cancel = emptyList() }) {
            cancel = emptyList()
            run("已处理取消请求", null) { repo.control(access, rows, TaskAction.CANCEL) }
        }
    }
}

@Composable
private fun ColumnScope.Manage(
    repo: OfflineRepository, access: Access, state: OfflineState, cards: List<HomeVideo>, covers: CoverLoader, run: Operation,
) {
    val rows = remember(state.files) { state.files.values.sortedByDescending { it.asset.size } }
    val images = remember(cards) { cards.associateBy { it.videoId } }
    var draft by remember { mutableStateOf(CopySelection()) }
    var confirming by remember { mutableStateOf<CopySelection?>(null) }
    var changed by remember { mutableStateOf(false) }
    val selection = remember(state.files, draft) { draft.current(state.files) }
    val selected = selection.files
    val all = selection.covers(state.files)
    LaunchedEffect(selection, draft) {
        if (selection != draft) {
            changed = true
            draft = selection
        }
    }
    fun select(value: CopySelection) {
        changed = false
        draft = value
    }
    val summary = "${selected.size} 条 · ${capacity(selected.sumOf { it.asset.size })}"
    val updates = selected.filter { it.asset.videoId in state.updates && it.asset.videoId !in state.tasks }
    if (changed) Text("所选副本已变化，已取消失效项的勾选，请重新核对。", style = MaterialTheme.typography.bodySmall)
    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
        item {
            Text("按体积从大到小 · ${rows.size} 条")
            FlowRow {
                TextButton({
                    select(if (all) CopySelection() else CopySelection(rows.toSet()))
                }) { Text(if (all) "取消全选" else "全选") }
                TextButton({
                    run(null, null) {
                        val shortcut = repo.inactive(access)
                        select(CopySelection(rows.filter { it.asset.videoId in shortcut }.toSet(), shortcut))
                    }
                }) { Text("选中 30 天未播放") }
                TextButton({ run("已提交更新", Page.TASKS) { repo.manage(access, updates, emptySet(), true) } },
                    enabled = updates.isNotEmpty()) { Text("更新 ${updates.size} 条") }
            }
        }
        items(rows, key = { it.token }) { file ->
            val id = file.asset.videoId
            val detail = "${file.author} · ${capacity(file.asset.size)}" + if (id in state.updates) " · 有新版" else ""
            Choice(file.title.ifBlank { id }, detail, file in selected, {
                select(CopySelection(if (it) selected + file else selected - file, selection.shortcut - id))
            }) { Thumbnail(images[id]?.cover, access.revision, covers) }
        }
    }
    Button({ confirming = selection }, Modifier.fillMaxWidth(), enabled = selected.isNotEmpty(),
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)) {
        Text("移除 $summary")
    }
    confirming?.let { snapshot ->
        val close = { confirming = null }
        if (snapshot != selection) {
            AlertDialog(onDismissRequest = close, title = { Text("所选副本已变化") },
                text = { Text("本次移除已取消，未删除任何副本。请重新核对勾选和体积。") },
                confirmButton = { TextButton(close) { Text("重新核对") } })
        } else {
            ConfirmRemoval("移除 $summary？",
                "仅移除本机所选副本和对应更新任务。在读文件稍后释放。保留网盘原件、其他设备副本、列表和观看点。再次手动下载前，不会自动下载这些视频。",
                "确认移除", close) {
                close()
                run("已移除本机副本", Page.GRID) {
                    repo.manage(access, snapshot.files.toList(), snapshot.shortcut, false)
                }
            }
        }
    }
}
