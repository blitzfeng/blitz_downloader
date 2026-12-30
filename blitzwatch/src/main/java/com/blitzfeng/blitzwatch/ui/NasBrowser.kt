package com.blitzfeng.blitzwatch.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.blitzfeng.blitzwatch.R
import com.blitz.core.nas.PersonalFailure
import com.blitzfeng.blitzwatch.data.connection.ConnectionFailure
import com.blitzfeng.blitzwatch.data.connection.HomeSource
import com.blitzfeng.blitzwatch.data.connection.Problem
import com.blitzfeng.blitzwatch.data.connection.homeSource
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.*

@Composable
internal fun NasBrowser(
    car: Boolean, source: HomeSource, nas: NasWatch, settings: () -> Unit,
    configure: () -> Unit, play: () -> Unit, tabs: @Composable () -> Unit,
) {
    val pages = if (source == HomeSource.Collections) listOf(Destination.Albums, Destination.Recent)
        else listOf(Destination.Folders, Destination.Videos, Destination.Recent)
    var selected by rememberSaveable { mutableStateOf(pages.first()) }
    val content: @Composable () -> Unit = {
        tabs()
        NasContent(car, source, nas, selected, configure, play)
    }
    if (car) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = if (maxWidth >= 600.dp) 104.dp else 80.dp
            Row {
                Column(Modifier.width(width).fillMaxHeight()) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        for (page in pages) NavigationButton(page, true, 80.dp, selected == page, { selected = page })
                    }
                    NavigationButton(Destination.Settings, true, 64.dp, false, settings)
                }
                Column(Modifier.weight(1f)) { content() }
            }
        }
    } else {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f)) { content() }
            Row(Modifier.fillMaxWidth().padding(vertical = BlitzSpacing.inline)) {
                for (page in pages) NavigationButton(page, false, 64.dp, selected == page, { selected = page }, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun NasContent(
    car: Boolean, source: HomeSource, nas: NasWatch, selected: Destination, configure: () -> Unit, play: () -> Unit,
) {
    val state by nas.library.state.collectAsStateWithLifecycle()
    val status by nas.connection.status.collectAsStateWithLifecycle()
    var failure by remember { mutableStateOf<String?>(null) }
    val failed = failure != null
    var opening by remember(source) { mutableStateOf(true) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(source, attempt) {
        failure = null
        try {
            nas.enter(source)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = when (e) {
                is PersonalFailure -> e.hint
                is ConnectionFailure -> e.problem.homeHint
                else -> "读取家庭配置失败，请重新配置。"
            }
        } finally {
            opening = false
        }
    }
    DisposableEffect(source) { onDispose { nas.leave() } }
    val configured = state.scope?.homeSource == source
    val authorized = configured && !failed && !state.loginRequired && state.problem != Problem.DENIED
    val revision = state.revision?.takeIf { authorized }
    val retry: () -> Unit = { attempt++ }
    if (!configured && !failed) {
        if (opening) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                LibraryPrompt(car, "尚未配置家庭 NAS",
                    if (source == HomeSource.Collections) "登录个人账号或手动连接家庭 NAS，按合集顺序观看视频。"
                    else "登录个人账号或手动连接家庭 NAS，按文件夹浏览视频。",
                    "配置家庭 NAS", configure,
                    Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                        .padding(horizontal = BlitzSpacing.content))
            }
        }
        return
    }
    val connectionInfo: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(when {
                failed -> failure.orEmpty()
                state.busy -> "连接中 · $status"
                state.problem != null -> "$status\n检查失败 · ${state.problem?.homeHint}" +
                    if (revision != null) "，已保留上次完整索引。" else ""
                else -> status
            }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                color = if (failed || state.problem != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant)
            if ((failed || configured) && !state.busy) {
                TextButton(retry, Modifier.heightIn(min = BlitzSpacing.touchTarget)) {
                    Text(if (state.problem == null) "刷新" else "重试")
                }
            }
        }
    }
    if (revision == null) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(BlitzSpacing.content),
            verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
            connectionInfo()
            if (!configured || failed || !state.busy) {
                Button(configure, Modifier.heightIn(min = BlitzSpacing.touchTarget)) { Text("配置家庭 NAS") }
            }
        }
        return
    }
    key(revision.localId) {
        val rows by produceState<Result<List<HomeRow>>?>(null, revision, attempt) {
            value = runCatching { nas.rows(revision) }
        }
        val value = rows
        if (value?.isSuccess == true) {
            val owner = rememberCoroutineScope()
            var error by remember { mutableStateOf(false) }
            NasListing(selected, revision, nas.covers, value.getOrThrow(), {
                connectionInfo()
                if (error) Text("作品已更新或读取失败，请刷新后重试。", color = MaterialTheme.colorScheme.error)
            }) { group, item, random, resume ->
                owner.launch {
                    if (runCatching { nas.play(state, group, item, random, resume) }.getOrDefault(false)) play()
                    else error = true
                }
            }
        } else if (value == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else TextButton(retry) { Text("重新读取本机资料") }
    }
}

@Composable
private fun NasListing(
    page: Destination, revision: HomeRevision, covers: CoverLoader, rows: List<HomeRow>,
    status: @Composable () -> Unit, play: (List<HomeRow>, HomeRow, Boolean, Boolean) -> Unit,
) {
    var folder by rememberSaveable { mutableStateOf("") }
    var album by rememberSaveable { mutableStateOf<String?>(null) }
    var term by rememberSaveable { mutableStateOf("") }
    var order by rememberSaveable { mutableStateOf(HomeOrder.NAME) }
    val state = rememberSaveableStateHolder()
    val browse = page == Destination.Folders || page == Destination.Videos
    val directory = folder.takeIf { page == Destination.Folders }
    val listing = remember(rows, directory, term, order, browse) {
        if (browse) homeListing(rows, directory, term, order) else null
    }
    val albums = remember(rows) { rows.groupBy { it.folder } }
    val detail = album?.takeIf { page == Destination.Albums }
    val current = albums[detail]
    val back = {
        if (detail != null) album = null else folder = folder.substringBeforeLast('/', "")
    }
    val nested = detail != null || !directory.isNullOrEmpty()
    BackHandler(nested, back)
    val videos = remember(rows, page, current, listing) {
        when (page) {
            Destination.Recent -> rows.filter { it.updatedMs != null }.sortedByDescending { it.updatedMs }
            Destination.Albums -> current.orEmpty()
            else -> listing?.videos.orEmpty()
        }
    }
    val resume = remember(videos) { videos.filter { it.resumable }.maxByOrNull { it.updatedMs ?: 0 } }
    state.SaveableStateProvider("${page.name}/${directory.orEmpty()}/${detail.orEmpty()}") {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = BlitzSpacing.content,
            vertical = BlitzSpacing.inline), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
            item { status() }
            if (nested) item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(back) { Icon(painterResource(R.drawable.ic_back), "返回上一级") }
                    Text(current?.firstOrNull()?.groupTitle ?: detail ?: folder,
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
            }
            if (page == Destination.Albums && detail == null) {
                items(albums.keys.toList(), key = { "album/$it" }) { key ->
                    val group = albums.getValue(key)
                    NasRow(group.first().groupTitle, "${group.size} 个视频", group.cover(), revision, covers) {
                        album = key
                    }
                }
            }
            if (current != null) item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.content)) {
                    Thumbnail(current.cover(), revision, covers)
                    FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                        if (resume != null) Button({ play(videos, resume, false, true) },
                            Modifier.heightIn(min = BlitzSpacing.touchTarget)) { Text("续播") }
                        TextButton({ play(videos, videos.first(), false, false) }) { Text("全部播放") }
                        TextButton({ play(videos, videos.random(), true, false) }) { Text("随机播放") }
                    }
                }
            }
            if (browse) {
                item {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
                        itemVerticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(term, { term = it }, singleLine = true, label = { Text("搜索文件夹或视频") },
                            modifier = Modifier.widthIn(max = 360.dp))
                        TextButton({ order = if (order == HomeOrder.NAME) HomeOrder.MODIFIED else HomeOrder.NAME }) {
                            Text(order.title)
                        }
                    }
                }
                items(listing!!.directories, key = { "dir/$it" }) { name ->
                    NasRow(name, "文件夹", null, revision, covers) {
                        folder = if (folder.isEmpty()) name else "$folder/$name"
                    }
                }
            }
            items(videos, key = { it.videoId }) { row ->
                val progress = when {
                    row.intent == PlayIntent.ENDED -> "已播完"
                    row.positionMs != null -> "已播 ${time(row.positionMs)}"
                    else -> "未播放"
                }
                NasRow(row.title, "${row.groupTitle} · $progress", row.cover, revision, covers) {
                    play(videos, row, false, true)
                }
            }
            if (videos.isEmpty() && listing?.directories.isNullOrEmpty() &&
                !(page == Destination.Albums && detail == null && albums.isNotEmpty())) {
                item { Text(if (page == Destination.Recent) "暂无播放记录" else "暂无可播放的视频") }
            }
        }
    }
}

private fun List<HomeRow>.cover() = first().album ?: firstNotNullOfOrNull { it.cover }

@Composable
private fun NasRow(
    title: String, subtitle: String, cover: Cover?, revision: HomeRevision, covers: CoverLoader, click: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable(onClick = click)
        .heightIn(min = 68.dp).padding(BlitzSpacing.inline),
        horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.content),
        verticalAlignment = Alignment.CenterVertically) {
        Thumbnail(cover, revision, covers)
        ItemLabel(title, subtitle, Modifier.weight(1f))
    }
}
