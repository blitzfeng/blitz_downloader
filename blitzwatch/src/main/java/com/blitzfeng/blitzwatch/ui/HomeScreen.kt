package com.blitzfeng.blitzwatch.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.input.pointer.pointerInput
import com.blitzfeng.blitzwatch.data.connection.HomeSource
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.playback.Selection
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class Destination(val title: String, val icon: Int, val panel: Panel? = null) {
    All("全部", R.drawable.ic_all),
    Playlists("播放列表", R.drawable.ic_playlist),
    Offline("已离线", R.drawable.ic_offline),
    Authors("作者", R.drawable.ic_author, Panel.AUTHORS),
    Tags("标签", R.drawable.ic_tag, Panel.TAGS),
    Search("搜索", R.drawable.ic_search, Panel.SEARCH),
    Albums("全部合集", R.drawable.ic_all),
    Folders("文件夹", R.drawable.ic_playlist),
    Videos("全部视频", R.drawable.ic_all),
    Recent("最近播放", R.drawable.ic_repeat),
    Settings("设置", R.drawable.ic_settings),
}

@Composable
internal fun HomeScreen(
    car: Boolean,
    cloud: ConnectionState = ConnectionState(Step.IDLE),
    onConfigure: () -> Unit = {},
    library: LibraryState = LibraryState(),
    refresh: () -> Unit = {},
    repository: MediaLibraryRepository? = null,
    covers: CoverLoader? = null,
    order: VideoOrder = VideoOrder.DOWNLOADED,
    onOrder: (VideoOrder) -> Unit = {},
    returned: String? = null,
    onPlay: ((Selection) -> Unit)? = null,
    resumeBar: @Composable () -> Unit = {},
    recentId: String? = null,
    storage: () -> Unit = {},
    orderUnavailable: Boolean = false,
    nas: NasWatch? = null,
    configureNas: () -> Unit = {},
    playNas: () -> Unit = {},
    homeShorts: Boolean = false,
    selectShorts: (Boolean) -> Unit = {},
    onAccess: (() -> Unit)? = null,
    onSettings: () -> Unit,
) {
    val pages = rememberSaveableStateHolder()
    var page by rememberSaveable { mutableIntStateOf(0) }
    val change: (Int) -> Unit = { page = it.coerceIn(0, HomeSource.entries.size) }
    // 仅在家庭短视频实际可见时发现视频库。
    if (page == 0 && homeShorts && nas != null) {
        LaunchedEffect(nas.shorts, nas.shorts.attempt) { nas.shorts.enter() }
        DisposableEffect(nas.shorts) {
            onDispose {
                if (!nas.shorts.playback.active && nas.shorts.library.state.value.busy) nas.shorts.reset()
            }
        }
    }
    Column(Modifier.fillMaxSize().pointerInput(page) {
        var dx = 0f
        detectHorizontalDragGestures(
            onDragStart = { dx = 0f },
            onDragEnd = { if (kotlin.math.abs(dx) > 56.dp.toPx()) change(page + if (dx < 0) 1 else -1) },
        ) { _, delta -> dx += delta }
    }) {
        Row(
            Modifier.fillMaxWidth().padding(
                start = if (car) BlitzSpacing.section else BlitzSpacing.content,
                end = BlitzSpacing.inline, top = if (car) BlitzSpacing.cardGap else 4.dp,
                bottom = if (car) BlitzSpacing.inline else 0.dp,
            ).heightIn(min = if (car) 64.dp else BlitzSpacing.touchTarget),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
        ) {
            val wideBrand = car && LocalDensity.current.fontScale <= 1.25f
            Image(painterResource(R.drawable.watch_logo), null, Modifier.size(if (wideBrand) 42.dp else 32.dp))
            Text(
                stringResource(R.string.app_name), Modifier.weight(1f),
                style = if (wideBrand) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (page == 0 && nas != null) ShortSourcePicker(homeShorts, selectShorts, nas, library)
            if (page == 0 && (library.count ?: 0) > 0 && library.revision != null) UpdateAction(car, library, refresh)
            if (!car) {
                IconButton(onClick = onSettings, modifier = Modifier.size(BlitzSpacing.touchTarget)) {
                    Icon(painterResource(R.drawable.ic_settings), "设置", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        pages.SaveableStateProvider(if (page == 0 && homeShorts) "nas-shorts" else page) {
            if (page == 0) key(library.session, library.revision?.localId) {
                ShortVideos(car, cloud, onConfigure, library, refresh, repository, covers, order, onOrder,
                    returned, onPlay, resumeBar, recentId, storage, orderUnavailable, onSettings, nas?.shorts?.takeIf { homeShorts }, onAccess) { HomeTabs(page, change) }
            } else if (nas != null) {
                NasBrowser(car, HomeSource.entries[page - 1], nas, onSettings, configureNas, playNas) {
                    HomeTabs(page, change)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeTabs(index: Int, select: (Int) -> Unit) {
    PrimaryTabRow(selectedTabIndex = index, containerColor = MaterialTheme.colorScheme.background) {
        listOf("短视频", "合集", "家庭视频").forEachIndexed { i, name ->
            Tab(selected = i == index, onClick = { select(i) }) {
                Box(Modifier.heightIn(min = BlitzSpacing.touchTarget), contentAlignment = Alignment.Center) {
                    Text(name, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
                }
            }
        }
    }
}


@Composable
private fun ShortVideos(
    car: Boolean, cloud: ConnectionState, onConfigure: () -> Unit, library: LibraryState, refresh: () -> Unit,
    repository: MediaLibraryRepository?, covers: CoverLoader?, order: VideoOrder, onOrder: (VideoOrder) -> Unit,
    returned: String?, onPlay: ((Selection) -> Unit)?, resumeBar: @Composable () -> Unit, recentId: String?,
    storage: () -> Unit, orderUnavailable: Boolean, onSettings: () -> Unit, shorts: NasShorts?,
    onAccess: (() -> Unit)?, tabs: @Composable () -> Unit,
) {
    val libraryId = library.revision?.localId
    val filters = rememberSaveable(saver = HomeFilters.saver(libraryId, library.session)) { HomeFilters() }
    LaunchedEffect(car) {
        if (car && filters.draft != filters.applied) filters.apply(filters.applied, close = false)
    }
    val query = if (filters.applied.playlist == null) filters.applied.copy(order = order) else filters.applied
    val lists = if (shorts == null && repository != null && covers != null && library.revision != null && !library.loginRequired)
        rememberPlaylistHome(repository, library.revision, library.session, covers, filters, onPlay) else null
    val selected = lists?.active?.find { it.playlistId == query.playlist }
    val showLists = lists != null && filters.lists
    val position = rememberSaveable(query, saver = HomePosition.saver(libraryId, library.session, query)) { HomePosition() }
    // 本次返回可以定位暂停预览。再次进入首页时只认库中仍存在的续播点。
    val highlighted = returned ?: recentId
    var locating by remember { mutableStateOf(returned != null) }
    LaunchedEffect(returned, libraryId) {
        if (locating && returned != null && libraryId != null && repository != null) {
            repository.viewing.flush()
            val target = runCatching { repository.window(library.revision, position.index, returned, query) }.getOrNull()
            if (target?.get(target.position)?.videoId == returned) {
                position.library = libraryId
                position.video = returned
                position.offset = 0
            }
        }
        locating = false
    }
    val revision = library.revision
    val populated = (library.count ?: 0) > 0 && revision != null
    val enabled = !library.loginRequired && ((populated && repository != null) || lists != null)
    val watched by produceState<Int?>(null, libraryId, repository) {
        if (repository != null && libraryId != null) {
            repository.viewing.watchedCount(libraryId).collect { value = it }
        }
    }
    // 观看点可以频繁更新，只有已看集合改变才重读依赖它的查询。
    val watchedKey = watched.takeIf { query.watched != Watched.ANY || filters.draft.watched != Watched.ANY }
    val panel = filters.panel.takeIf { enabled }
    val authors = if (repository != null && revision != null && (panel == Panel.AUTHORS || query.author != null)) {
        key(watchedKey) { choices(repository, revision, query, Facet.AUTHOR) }
    } else null
    val tags = if (repository != null && revision != null && (panel == Panel.TAGS || query.tags.isNotEmpty())) {
        key(watchedKey) { choices(repository, revision, if (!car && panel == Panel.TAGS) filters.draft else query, Facet.TAG) }
    } else null
    val results: @Composable () -> Unit = {
        if (shorts != null && revision == null) {
            ShortLibraryPrompt(car, shorts, library, onConfigure)
        } else if (shorts == null && filters.offline && enabled && covers != null && onPlay != null) {
            OfflineScreen(car, covers, highlighted, storage, onPlay) { filters.open(null) }
        } else if (!locating) key(watched.takeIf { query.watched != Watched.ANY }, selected?.revision) {
            LibraryContent(car, cloud, onConfigure, library, refresh, repository, covers, position,
                filters, query, authors?.getOrNull().orEmpty(), tags?.getOrNull().orEmpty(), onOrder, highlighted, onPlay,
                lists, selected, orderUnavailable, onAccess)
        }
    }
    val panelContent: @Composable () -> Unit = {
        if (lists != null && showLists) {
            if (car || lists.page == null) PlaylistPanel(lists, car, query)
        } else if (panel != null && repository != null && revision != null) {
            FilterPanel(car, filters, panel, repository, revision, authors, tags)
        }
    }
    if (lists != null) PlaylistEditor(lists, query)
    BackHandler(query.playlist != null && panel == null && !showLists) { filters.apply(VideoQuery()) }
    BackHandler(car && (panel != null || showLists)) { filters.open(null) }
    Column(Modifier.fillMaxSize()) {
        if (car) {
            Row(Modifier.weight(1f).fillMaxWidth()) {
                CarRail(filters, enabled, onSettings, shorts == null)
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    tabs()
                    BoxWithConstraints(Modifier.weight(1f)) {
                        val sideBySide = maxWidth >= 536.dp && maxWidth >= 440.dp * LocalDensity.current.fontScale
                        val panelWidth = (maxWidth * 0.38f).coerceIn(212.dp, 288.dp)
                        Row(Modifier.fillMaxSize()) {
                            if (sideBySide && (panel != null || showLists)) {
                                Box(Modifier.width(panelWidth)) { panelContent() }
                            }
                            Box(Modifier.weight(1f)) { results() }
                        }
                        if (!sideBySide && (panel != null || showLists)) {
                            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { panelContent() }
                        }
                    }
                }
            }
            resumeBar()
        } else {
            tabs()
            Box(Modifier.weight(1f)) { results() }
            panelContent()
            resumeBar()
            Row(Modifier.fillMaxWidth().padding(vertical = BlitzSpacing.inline)) {
                val destinations = listOf(Destination.All, Destination.Authors, Destination.Tags) +
                    if (shorts == null) listOf(Destination.Playlists, Destination.Offline) else emptyList()
                destinations.forEach { item ->
                    val weight = if (LocalDensity.current.fontScale > 1.25f && item == Destination.Playlists) 1.4f else 1f
                    NavigationItem(item, false, 64.dp, filters, enabled, Modifier.weight(weight))
                }
            }
        }
    }
}

@Composable
private fun CarRail(filters: HomeFilters, enabled: Boolean, onSettings: () -> Unit, vps: Boolean) {
    BoxWithConstraints(Modifier.fillMaxHeight()) {
        val width = if (maxWidth >= 600.dp) 104.dp else 80.dp
        val height = ((maxHeight - 24.dp) / 7).coerceIn(64.dp, 104.dp)
        Column(Modifier.width(width).fillMaxHeight()) {
            BoxWithConstraints(Modifier.weight(1f)) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        NavigationItem(Destination.All, true, height, filters, enabled)
                        if (vps) {
                            NavigationItem(Destination.Playlists, true, height, filters, enabled)
                            NavigationItem(Destination.Offline, true, height, filters, enabled)
                        }
                    }
                    HorizontalDivider(Modifier.width(44.dp).padding(vertical = BlitzSpacing.inline))
                    Column {
                        NavigationItem(Destination.Authors, true, height, filters, enabled)
                        NavigationItem(Destination.Tags, true, height, filters, enabled)
                        NavigationItem(Destination.Search, true, height, filters, enabled)
                    }
                }
            }
            NavigationItem(Destination.Settings, true, height, filters, enabled, onSettings = onSettings)
        }
    }
}

@Composable
private fun NavigationItem(
    item: Destination,
    car: Boolean,
    minHeight: Dp,
    filters: HomeFilters,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onSettings: (() -> Unit)? = null,
) {
    val active = when {
        filters.offline -> item == Destination.Offline
        filters.lists -> item == Destination.Playlists
        filters.panel != null -> filters.panel == item.panel
        filters.applied.playlist != null -> item == Destination.Playlists
        else -> item == Destination.All
    }
    val onClick: (() -> Unit)? = when {
        item == Destination.Settings -> onSettings
        !enabled -> null
        item == Destination.Offline -> ({ filters.open(null); filters.offline = true })
        item == Destination.All -> ({ filters.apply(VideoQuery()) })
        item == Destination.Playlists -> ({
            val open = !filters.lists
            filters.open(null)
            filters.lists = open
        })
        item.panel != null -> ({ filters.open(item.panel) })
        else -> null
    }
    NavigationButton(item, car, minHeight, active, onClick, modifier)
}

@Composable
internal fun NavigationButton(
    item: Destination, car: Boolean, minHeight: Dp, active: Boolean,
    onClick: (() -> Unit)?, modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val action = if (onClick != null) {
        Modifier.clickable(role = Role.Button, onClick = onClick)
            .semantics { if (item != Destination.Settings) selected = active }
    } else {
        Modifier.semantics(mergeDescendants = true) {
            role = Role.Tab
            selected = active
            if (!active) disabled()
        }
    }
    val tint = when {
        active -> colors.secondary
        onClick != null -> colors.onSurfaceVariant
        else -> colors.onSurfaceVariant.copy(alpha = 0.82f)
    }
    Column(
        modifier.fillMaxWidth().heightIn(min = minHeight).then(action).testTag("navigation-${item.name}"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier.size(if (car) 68.dp else 52.dp, if (car) 40.dp else 32.dp)
                .then(if (active) Modifier.background(colors.secondaryContainer, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(item.icon), null, Modifier.size(if (car) 28.dp else 24.dp), tint)
        }
        Text(
            item.title, color = tint, textAlign = TextAlign.Center,
            style = when {
                car && LocalDensity.current.fontScale <= 1.25f -> MaterialTheme.typography.titleMedium
                !car && LocalDensity.current.fontScale > 1.25f -> MaterialTheme.typography.labelSmall
                else -> MaterialTheme.typography.labelMedium
            },
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

@Composable
private fun UpdateAction(car: Boolean, library: LibraryState, refresh: () -> Unit) {
    val compact = LocalDensity.current.fontScale > 1.25f
    TextButton(
        onClick = refresh, enabled = !library.busy,
        modifier = Modifier.heightIn(min = BlitzSpacing.touchTarget)
            .semantics { contentDescription = library.description },
    ) {
        if (car && !compact) Icon(painterResource(R.drawable.ic_refresh), null, Modifier.size(if (car) 26.dp else 20.dp))
        Column(Modifier.padding(start = if (car) BlitzSpacing.inline else 0.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                when {
                    library.busy -> "检查中"
                    compact && library.problem == null -> "检查"
                    else -> library.action
                },
                style = if (car) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodyMedium,
            )
            if (car && !compact && library.successMs != null) {
                val time = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(library.successMs))
                Text("上次成功 $time", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryContent(
    car: Boolean, cloud: ConnectionState, onConfigure: () -> Unit, library: LibraryState, refresh: () -> Unit,
    repository: MediaLibraryRepository?, covers: CoverLoader?, position: HomePosition,
    filters: HomeFilters, query: VideoQuery, authors: List<Candidate>, tags: List<Candidate>,
    onOrder: (VideoOrder) -> Unit,
    highlighted: String?, onPlay: ((Selection) -> Unit)?,
    lists: PlaylistHome?, selected: PlaylistSummary?, orderUnavailable: Boolean, onAccess: (() -> Unit)?,
) {
    val revision = library.revision
    val enabled = revision != null && revision.total > 0 && repository != null
    var count by remember(query, revision) {
        mutableStateOf(library.count.takeIf { query == VideoQuery(order = query.order) })
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val showSortLabel = maxWidth >= 300.dp * LocalDensity.current.fontScale
        val large = car && maxWidth >= 400.dp
        Column(Modifier.fillMaxSize().padding(horizontal = BlitzSpacing.content)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = if (large) 80.dp else 56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlowRow(
                    Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        selected?.name ?: "作品", Modifier.semantics { heading() },
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = if (large) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    count?.let {
                        Text(
                            it.toString(), Modifier.testTag("result-count")
                                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f), MaterialTheme.shapes.medium)
                                .padding(horizontal = BlitzSpacing.inline, vertical = 2.dp),
                            style = if (large) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Bold,
                        )
                    }
                }
                if (selected == null) OrderMenu(query.order, enabled && !orderUnavailable, showSortLabel, onOrder)
                else OrderMenu(query.order, enabled, showSortLabel, {
                    filters.apply(query.copy(order = it, manual = false), close = false)
                }, query.manual) { filters.apply(query.copy(manual = true), close = false) }
                if (!car) {
                    IconButton(onClick = { filters.open(Panel.SEARCH) }, enabled = enabled) {
                        Icon(painterResource(R.drawable.ic_search), "搜索")
                    }
                }
            }
            if (orderUnavailable && selected == null && enabled) {
                Text("读取设置失败，首页排序暂不可用。请到设置中点「重新读取」。",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (lists != null && selected != null) PlaylistActions(lists, selected, query)
            if (enabled) Conditions(filters, authors, tags)
            if (revision != null && revision.total > 0 && library.problem != null) {
                Text("检查失败，已保留本机资料 · " + library.problem.hint,
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            PullToRefreshBox(
                isRefreshing = library.checking && library.count != null,
                onRefresh = { if (cloud.saved != null && !library.busy) refresh() },
                modifier = Modifier.weight(1f),
            ) {
                if (revision != null && (revision.total > 0 || selected != null) && repository != null && covers != null) {
                    VideoGrid(car, revision, repository, covers, position, query, highlighted,
                        onPlay?.let { play -> { id -> play(Selection(revision, library.session, query, id)) } }
                    ) { count = it }
                    if (count == 0 && selected != null && !query.filtered) {
                        Text(if (selected.count == 0) "列表为空，请在管理中添加视频" else "暂无可用资料，请在管理中查看成员")
                    } else if (count == 0) NoMatches { filters.apply(VideoQuery(playlist = query.playlist), close = false) }
                } else {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        LibraryStatus(car, cloud, onConfigure, library, refresh, onAccess,
                            Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight))
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryStatus(
    car: Boolean, cloud: ConnectionState, onConfigure: () -> Unit,
    library: LibraryState, refresh: () -> Unit, onAccess: (() -> Unit)?, modifier: Modifier,
) {
    if (cloud.saved == null && onAccess != null) {
        val personal = cloud.personalSite != null
        LibraryPrompt(car, cloud.summary,
            if (personal) "可切换到家庭来源，或在网盘配置中选择 VPS 视频库。"
            else "使用 VPS OpenList 账号接入家庭 NAS，也可扫码或手动配置。",
            if (personal) "切换到家庭短视频" else "登录个人账号", onAccess, modifier,
            enabled = cloud.step != Step.RESTORE, alternate = onConfigure)
        return
    }
    LibraryPrompt(
        car, cloud.summary,
        if (cloud.saved == null) "使用 OpenList 只读账号连接视频库。" else library.description,
        if (cloud.saved == null) "网盘配置" else library.action,
        if (cloud.saved == null) onConfigure else refresh, modifier,
        enabled = cloud.step != Step.RESTORE && !library.busy,
        alternate = onConfigure.takeIf { cloud.saved != null },
    )
}

@Composable
internal fun LibraryPrompt(
    car: Boolean, title: String, description: String, action: String, primary: () -> Unit, modifier: Modifier,
    enabled: Boolean = true, alternate: (() -> Unit)? = null,
) {
    Column(
        modifier.fillMaxWidth().padding(end = BlitzSpacing.inline, top = BlitzSpacing.section, bottom = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        LibraryIllustration(Modifier.width(if (car) 216.dp else 176.dp))
        Text(
            title, Modifier.padding(top = BlitzSpacing.content), textAlign = TextAlign.Center,
            style = if (car) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )
        Text(
            description,
            Modifier.padding(top = BlitzSpacing.inline),
            textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = if (car) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodyMedium,
        )
        Button(
            onClick = primary,
            enabled = enabled,
            modifier = Modifier.padding(top = BlitzSpacing.section).heightIn(min = BlitzSpacing.touchTarget),
        ) {
            Text(action, style = MaterialTheme.typography.titleMedium)
        }
        if (alternate != null) {
            TextButton(onClick = alternate, modifier = Modifier.heightIn(min = BlitzSpacing.touchTarget)) {
                Text("网盘配置")
            }
        }
    }
}

@Preview(widthDp = 360, heightDp = 800)
@Composable
private fun PhoneDay() {
    WatchTheme(false) { Surface(color = MaterialTheme.colorScheme.background) { HomeScreen(false) {} } }
}

@Preview(widthDp = 720, heightDp = 1100)
@Composable
private fun CarNight() {
    WatchTheme(true) { Surface(color = MaterialTheme.colorScheme.background) { HomeScreen(true) {} } }
}
