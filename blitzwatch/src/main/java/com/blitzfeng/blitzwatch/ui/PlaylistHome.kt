package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.connection.localPlaylists
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.playback.Selection
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

internal enum class ListPage(val title: String) {
    CREATE("新建播放列表"), MANAGE("管理播放列表"), EDIT("排序与移除"), ADD("添加视频"),
    RENAME("重命名"), DELETE("删除列表"), TRASH("回收站"), RESTORE("恢复播放列表"),
    CLEAN("清理失效视频"), ORDER("调整列表顺序"),
}

internal class PlaylistHome(
    val media: MediaLibraryRepository, val store: PlaylistRepository, val covers: CoverLoader,
    val filters: HomeFilters, private val scope: CoroutineScope, val play: ((Selection) -> Unit)?,
) {
    val revision get() = store.revision
    var rows by mutableStateOf<List<PlaylistSummary>>(emptyList())
    val active get() = rows.filterNot { it.deleted }
    var page by mutableStateOf<ListPage?>(null)
    var target by mutableStateOf<PlaylistSummary?>(null)
    var failure by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    var removal by mutableStateOf<Removal?>(null)
    var sort: Int
        get() = filters.listOrder
        set(value) { filters.listOrder = value }

    fun open(next: ListPage?, row: PlaylistSummary? = null) {
        if (busy) return
        target = row
        page = next
        failure = null
    }

    fun submit(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        failure = null
        scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                failure = (e as? PlaylistConflict)?.message ?: "操作失败，请重试"
            } finally {
                busy = false
            }
        }
    }

    fun select(key: String?, keepOpen: Boolean = false) {
        filters.apply(VideoQuery(playlist = key), close = !keepOpen)
        page = null
        failure = null
    }

    fun start(query: VideoQuery, point: PlaybackPoint? = null) = submit {
        media.viewing.flush()
        val request = store.start(query, point = point)
        if (request == null) failure = "没有后续作品，请重新选择" else {
            page = null
            filters.open(null)
            play?.invoke(Selection(revision, store.session, query, request.selected, prepared = request))
        }
    }
}

@Composable
internal fun rememberPlaylistHome(
    media: MediaLibraryRepository, revision: HomeRevision, session: Long, covers: CoverLoader,
    filters: HomeFilters, onPlay: ((Selection) -> Unit)?,
): PlaylistHome = key(revision, session, filters) {
    val binding by remember { media.syncDao().binding(revision.localId) }.collectAsStateWithLifecycle(null)
    key(binding ?: ListBinding()) {
        val scope = rememberCoroutineScope()
        val latest by rememberUpdatedState(onPlay)
        val home = remember {
            PlaylistHome(media, media.playlists(revision, session), covers, filters, scope,
                if (onPlay == null) null else { selection -> latest?.invoke(selection) })
        }
        LaunchedEffect(home) {
            home.store.observe().catch { home.failure = "读取列表失败" }.collect { rows ->
                home.rows = rows
                val list = filters.applied.playlist
                if (list != null && rows.none { it.playlistId == list && !it.deleted }) home.select(null)
            }
        }
        home
    }
}

@Composable
internal fun PlaylistRow(
    row: PlaylistSummary, revision: HomeRevision, covers: CoverLoader, chosen: Boolean,
    click: () -> Unit, trailing: @Composable RowScope.() -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large)
        .background(if (chosen) colors.secondaryContainer else colors.surface),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).semantics { selected = chosen }.clickable(onClick = click)
            .heightIn(min = 68.dp).padding(BlitzSpacing.inline),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
            Thumbnail(row.cover, revision, covers)
            val suffix = when {
                revision.scope.localPlaylists -> " · 仅本机"
                row.deleted || row.pending > 0 || row.conflictOf != null -> " · ${row.syncLabel}"
                row.recent -> " · 最近播放"
                else -> ""
            }
            if (row.deleted) {
                Column(Modifier.weight(1f)) {
                    Text(row.name, style = MaterialTheme.typography.titleMedium)
                    Text("${row.count} 条$suffix", style = MaterialTheme.typography.bodySmall)
                }
            } else ItemLabel(row.name, "${row.count} 条$suffix", Modifier.weight(1f))
        }
        trailing()
    }
}

@Composable
internal fun PlaylistPanel(home: PlaylistHome, car: Boolean, query: VideoQuery) {
    LaunchedEffect(home) { home.media.sync?.trigger("进入列表") }
    val close = { home.filters.open(null) }
    val position by remember(home) { home.media.syncDao().observe(home.revision.localId) }.collectAsStateWithLifecycle(null)
    if (position?.isolated == true) {
        WatchSheet("播放列表", close) {
            Text("授权空间已更改，原列表已隔离。请核对原绑定后在设置中立即同步。")
        }
        return
    }
    val rows = home.active
    val labels = listOf("最近播放", "最近创建", "手动排序")
    val sorted = when (home.sort) {
        0 -> rows.sortedByDescending { it.played }
        1 -> rows.sortedByDescending { it.created }
        else -> rows
    }
    val body: @Composable ColumnScope.() -> Unit = {
        LazyColumn(Modifier.weight(1f, fill = car).fillMaxWidth().testTag("playlists")) {
            item {
                var menu by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        TextButton({ menu = true }) { Text(labels[home.sort]) }
                        DropdownMenu(menu, { menu = false }) {
                            labels.forEachIndexed { i, label ->
                                DropdownMenuItem({ Text(label) }, { home.sort = i; menu = false })
                            }
                        }
                    }
                    TextButton({ home.open(ListPage.TRASH) }) { Text("回收站") }
                }
                if (home.sort == 2 && rows.size > 1) TextButton({ home.open(ListPage.ORDER) }) { Text("调整列表顺序") }
                if (car) TextButton({ home.select(null, true) }) { Text("全部视频") }
                Text(when {
                    home.revision.scope.localPlaylists -> "本机列表 · ${rows.size} 张 · 登录个人账号可使用家庭同步列表"
                    rows.isEmpty() -> "还没有播放列表"
                    else -> "我的列表 · ${rows.size} 张 · ${home.rows.sumOf { it.pending }} 项待同步"
                },
                    Modifier.padding(BlitzSpacing.inline), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                home.failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            items(sorted, key = { it.playlistId }) { row ->
                PlaylistRow(row, home.revision, home.covers, query.playlist == row.playlistId,
                    { home.select(row.playlistId, car) }) {
                    if (!car) TextButton({ home.open(ListPage.MANAGE, row) }) { Text("管理") }
                }
            }
            if (car) item {
                val selected = rows.find { it.playlistId == query.playlist }
                if (selected != null) FilledTonalButton({ home.open(ListPage.MANAGE, selected) },
                    Modifier.fillMaxWidth().heightIn(min = BlitzSpacing.touchTarget)) { Text("管理列表") }
            }
        }
        Button({ home.open(ListPage.CREATE) }, Modifier.fillMaxWidth().heightIn(min = BlitzSpacing.touchTarget)) {
            Text(if (car) "新建列表" else "新建播放列表")
        }
    }
    if (!car) WatchSheet("我的播放列表", close, body)
    else Surface(Modifier.fillMaxSize().padding(bottom = BlitzSpacing.cardGap),
        shape = MaterialTheme.shapes.extraLarge, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(BlitzSpacing.inline)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("播放列表", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                IconButton(close) { Icon(painterResource(R.drawable.ic_collapse), "收起") }
            }
            body()
        }
    }
}

@Composable
internal fun PlaylistActions(home: PlaylistHome, row: PlaylistSummary, query: VideoQuery) {
    val full = VideoQuery(playlist = row.playlistId)
    val saved by key(home, row.playlistId) {
        produceState<PlaybackPoint?>(null) {
            home.media.viewing.observe(home.revision.localId, home.store.session, "playlist/${row.playlistId}")
                .catch { home.failure = "读取续播进度失败" }.collect { value = it }
        }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically) {
        saved?.let { point ->
            TextButton({ home.start(full, point) }, Modifier.testTag("playlist-resume")) {
                Text(if (point.intent == PlayIntent.ENDED) "重新播放" else "继续播放")
            }
        }
        TextButton({ home.start(query) }, enabled = row.count > 0) {
            Text(if (query.filtered) "播放筛选结果" else "播放全部")
        }
        TextButton({ home.open(ListPage.MANAGE, row) }) { Text("管理") }
        if (query.filtered) TextButton({ home.select(row.playlistId) }) { Text("返回整表") }
    }
    if (home.page == null) home.failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}
