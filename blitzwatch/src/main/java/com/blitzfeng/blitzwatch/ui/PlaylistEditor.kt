package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.data.connection.localPlaylists
import com.blitzfeng.blitzwatch.data.connection.shortLibraryId
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing

@Composable
internal fun ListName(value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth().testTag("playlist-name"),
        label = { Text("列表名称") }, singleLine = true)
}

@Composable
internal fun ListButtons(close: () -> Unit, label: String, enabled: Boolean, confirm: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = BlitzSpacing.inline),
        horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
        FilledTonalButton(close, Modifier.heightIn(min = BlitzSpacing.touchTarget)) { Text("取消") }
        Button(confirm, Modifier.weight(1f).heightIn(min = BlitzSpacing.touchTarget), enabled = enabled) { Text(label) }
    }
}

@Composable
private fun <T> RowScope.Arrows(rows: MutableList<T>, index: Int) {
    for (step in listOf(-1, 1)) {
        val next = index + step
        IconButton({ rows.add(next, rows.removeAt(index)) }, enabled = next in rows.indices,
            modifier = Modifier.semantics { contentDescription = (if (step < 0) "上移" else "下移") + "第${index + 1}项" }) {
            Text(if (step < 0) "↑" else "↓", style = MaterialTheme.typography.titleLarge)
        }
    }
}

@Composable
internal fun PlaylistEditor(home: PlaylistHome, query: VideoQuery) {
    val page = home.page ?: return
    val row = home.target
    val close = { home.open(null) }
    key(page, row?.playlistId) {
        if (page == ListPage.DELETE && row != null) {
            AlertDialog(onDismissRequest = close, title = { Text("删除「${row.name}」？") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(if (home.revision.scope.localPlaylists) "列表将移入本机回收站，网盘原件保留。"
                            else "删除将同步到其他设备，服务器确认后可在 30 天内恢复。待同步期间不计时，网盘原件和本机文件保留。")
                        home.failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                },
                dismissButton = { TextButton(close) { Text("取消") } },
                confirmButton = {
                    TextButton({
                        home.submit {
                            home.store.delete(row.playlistId, row.revision)
                            if (query.playlist == row.playlistId) home.select(null)
                            home.page = ListPage.TRASH
                        }
                    }, enabled = !home.busy) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
                })
        } else WatchSheet(page.title, close) {
            home.failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (home.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            when (page) {
                ListPage.TRASH -> {
                    val trash = home.rows.filter { it.deleted }
                    LazyColumn(Modifier.fillMaxWidth().weight(1f, false)) {
                        item { Text(if (trash.isEmpty()) "回收站为空" else "服务器确认后保留 30 天") }
                        items(trash, key = { it.playlistId }) {
                            val restore = { if (!it.expired) home.open(ListPage.RESTORE, it) }
                            PlaylistRow(it, home.revision, home.covers, false, restore) {
                                TextButton(restore, Modifier.heightIn(min = BlitzSpacing.touchTarget), enabled = !it.expired) { Text("恢复") }
                            }
                        }
                    }
                }
                ListPage.ORDER -> {
                    val before = remember { home.active }
                    val draft = remember { before.toMutableStateList() }
                    LazyColumn(Modifier.weight(1f, false)) {
                        itemsIndexed(draft, key = { _, list -> list.playlistId }) { i, list ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                ItemLabel(list.name, "${list.count} 条", Modifier.weight(1f))
                                Arrows(draft, i)
                            }
                        }
                    }
                    ListButtons(close, "保存顺序", !home.busy) {
                        home.submit {
                            home.store.sortLists(before.map { it.playlistId }, draft.map { it.playlistId })
                            home.page = null
                        }
                    }
                }
                ListPage.CREATE, ListPage.RENAME, ListPage.RESTORE -> NameEditor(home, page, row, query, close)
                ListPage.ADD -> AddMembers(home, requireNotNull(row), query, close)
                ListPage.MANAGE, ListPage.EDIT, ListPage.CLEAN ->
                    ManageMembers(home, page, requireNotNull(row), close)
                ListPage.DELETE -> Unit
            }
        }
    }
}

@Composable
private fun ColumnScope.NameEditor(home: PlaylistHome, page: ListPage, row: PlaylistSummary?,
    query: VideoQuery, close: () -> Unit) {
    var name by remember { mutableStateOf(row?.name.orEmpty()) }
    var auto by remember { mutableStateOf(false) }
    var include by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<List<String>?>(null) }
    if (page == ListPage.CREATE && query.filtered) LaunchedEffect(Unit) {
        result = runCatching { home.media.orderedIds(home.revision, query) }.getOrNull()
        if (result == null) home.failure = "读取筛选结果失败"
    }
    Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState())) {
        ListName(name) { name = it }
        if (page == ListPage.CREATE && home.revision.scope.shortLibraryId == null) AutoOffline(auto) { auto = it }
        if (page == ListPage.RESTORE && home.revision.scope.shortLibraryId == null) Text("恢复后本机自动离线保持关闭")
        result?.let { ids ->
            Row(Modifier.fillMaxWidth().heightIn(min = BlitzSpacing.touchTarget).clickable { include = !include },
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(include, null)
                Text("加入全部筛选结果（${ids.size} 条）")
            }
        }
        Text(if (home.revision.scope.localPlaylists) "仅保存在本机" else "仅保存在本机 · 待同步", style = MaterialTheme.typography.bodyMedium)
    }
    ListButtons(close, when (page) {
        ListPage.RESTORE -> "确认恢复"
        ListPage.CREATE -> "创建"
        else -> "保存"
    }, !home.busy) {
        home.submit {
            when (page) {
                ListPage.CREATE -> home.select(home.store.create(name, if (include) result.orEmpty() else emptyList(), auto))
                ListPage.RESTORE -> {
                    requireNotNull(row)
                    home.store.restore(row.playlistId, row.revision, name)
                    home.select(row.playlistId)
                }
                else -> {
                    requireNotNull(row)
                    home.store.rename(row.playlistId, row.revision, name)
                    home.page = null
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.AddMembers(home: PlaylistHome, row: PlaylistSummary, query: VideoQuery, close: () -> Unit) {
    val source = if (query.playlist == row.playlistId) VideoQuery() else query
    val ids by produceState<List<String>?>(null) {
        value = runCatching { home.media.orderedIds(home.revision, source) }.getOrNull()
        if (value == null) home.failure = "读取作品失败"
    }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val videos = ids.orEmpty()
    TextButton({ selected = if (selected.size == videos.size) emptySet() else videos.toSet() }) {
        Text(if (selected.size == videos.size) "取消全选" else "全选（${videos.size} 条）")
    }
    LazyColumn(Modifier.weight(1f, false).fillMaxWidth()) {
        items(videos, key = { it }) { id ->
            val result by videoCard(home.media.viewing, home.revision, id)
            val card = result?.getOrNull()
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag("add-$id").clickable {
                selected = if (id in selected) selected - id else selected + id
            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                Checkbox(id in selected, null)
                Thumbnail(card, home.revision, home.covers)
                ItemLabel(card?.description ?: "读取中", card?.author.orEmpty(), Modifier.weight(1f))
            }
        }
    }
    ListButtons(close, "加入（${selected.size}）", !home.busy && selected.isNotEmpty()) {
        val batch = videos.filter { it in selected }
        home.submit {
            home.store.add(row.playlistId, row.revision, batch)
            home.page = null
        }
    }
}

@Composable
private fun ColumnScope.ManageMembers(home: PlaylistHome, page: ListPage, row: PlaylistSummary, close: () -> Unit) {
    val managing = page == ListPage.MANAGE
    val editing = page == ListPage.EDIT
    val list = row.playlistId
    val version = if (managing) home.active.find { it.playlistId == list }?.revision ?: row.revision else row.revision
    val current = home.active.find { it.playlistId == list } ?: row
    var auto by remember(list, version) { mutableStateOf(current.autoOffline) }
    val members = remember(version) { mutableStateListOf<PlaylistVideo>() }
    var loaded by remember(version) { mutableStateOf(false) }
    val remove = remember { mutableStateMapOf<String, Boolean>() }
    LaunchedEffect(version) {
        try {
            val rows = home.store.members(list, version)
            members.addAll(if (page == ListPage.CLEAN) rows.filter { it.available == false } else rows)
            loaded = true
        } catch (_: PlaylistConflict) {
            home.failure = "列表已变化，请重新打开"
        } catch (_: android.database.SQLException) {
            home.failure = "读取成员失败，请重试"
        }
    }
    if (!loaded) return
    if (managing) home.removal?.takeIf { it.list == list }?.let { receipt ->
        TextButton({
            home.submit {
                home.store.undo(receipt)
                home.removal = null
            }
        }) { Text("撤销移除") }
    }
    LazyColumn(Modifier.weight(1f, false).fillMaxWidth().testTag("playlist-members")) {
        item {
            when {
                managing -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Thumbnail(row.cover, home.revision, home.covers)
                        ItemLabel(row.name, "${members.size} 条 · ${if (home.revision.scope.localPlaylists) "仅本机" else current.syncLabel}", Modifier.weight(1f).padding(start = BlitzSpacing.inline))
                        TextButton({ home.open(ListPage.RENAME, current) }) { Text("重命名") }
                    }
                    if (home.revision.scope.shortLibraryId == null) AutoOffline(auto) { auto = it }
                    if (auto != current.autoOffline) {
                        Button({ home.submit { home.store.automatic(list, version, auto) } }, enabled = !home.busy) {
                            Text("保存自动离线设置")
                        }
                    }
                    TextButton({ home.open(ListPage.EDIT, current) }) { Text("排序 / 移除") }
                }
                editing -> Text("箭头调整顺序，勾选要从列表移除的视频。")
                else -> Text("将移除「${row.name}」中仍失效的引用，其他列表、网盘原件和本机文件保留。")
            }
        }
        itemsIndexed(members, key = { _, video -> video.videoId }) { i, video ->
            val key = video.videoId
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                if (editing) Checkbox(remove[key] == true, { remove[key] = it }, Modifier.testTag("remove-$key"))
                else Text((i + 1).toString())
                if (!editing || androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.25f) {
                    Thumbnail(video.cover, home.revision, home.covers)
                }
                ItemLabel(video.title ?: key, when (video.available) {
                    true -> video.author.orEmpty()
                    false -> "已失效 · 完整索引已移除"
                    null -> "资料未获取，请更新视频库"
                } + if (key in LocalOffline.current.files) " · 已离线" else "", Modifier.weight(1f))
                if (editing) Arrows(members, i)
            }
        }
        if (managing) item {
            if (members.any { it.available == false }) {
                TextButton({ home.open(ListPage.CLEAN, current) }) { Text("清理失效视频") }
            }
            TextButton({ home.open(ListPage.DELETE, current) }) { Text("删除列表", color = MaterialTheme.colorScheme.error) }
        }
    }
    if (managing) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
            FilledTonalButton({ home.open(ListPage.ADD, current) }, Modifier.weight(1f).heightIn(min = 48.dp)) {
                Text("添加视频")
            }
            if (home.play != null) Button({ home.start(VideoQuery(playlist = list)) }, Modifier.weight(1f).heightIn(min = 48.dp),
                enabled = members.isNotEmpty()) { Text("播放全部") }
        }
    } else ListButtons(close, if (editing) "保存顺序" else "确认清理", !home.busy) {
        val order = members.filterNot { remove[it.videoId] == true }.map { it.videoId }
        home.submit {
            home.removal = if (editing) home.store.save(list, version, order)
                else { home.store.clean(list, members.toList()); null }
            home.page = ListPage.MANAGE
        }
    }
}
