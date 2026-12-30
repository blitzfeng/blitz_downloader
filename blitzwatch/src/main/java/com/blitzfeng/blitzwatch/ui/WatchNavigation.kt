package com.blitzfeng.blitzwatch.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.blitzfeng.blitzwatch.playback.Selection
import com.blitzfeng.blitzwatch.data.library.VideoQuery
import com.blitzfeng.blitzwatch.data.library.PlaybackPoint
import com.blitzfeng.blitzwatch.data.library.PlayIntent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.catch
import androidx.compose.ui.Alignment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.blitzfeng.blitzwatch.data.connection.Problem
import com.blitzfeng.blitzwatch.data.Appearance
import com.blitzfeng.blitzwatch.data.LayoutMode
import com.blitzfeng.blitzwatch.data.PlayCount
import com.blitzfeng.blitzwatch.playback.PlaybackSession
import com.blitzfeng.blitzwatch.data.library.LibraryState
import com.blitzfeng.blitzwatch.data.library.VideoOrder
import com.blitzfeng.blitzwatch.data.library.CoverLoader
import com.blitzfeng.blitzwatch.data.library.MediaLibraryRepository

@Composable
internal fun WatchNavigation(
    state: WatchState,
    display: DisplayMode,
    onLayout: (LayoutMode) -> Unit,
    onAppearance: (Appearance) -> Unit,
    portrait: Boolean,
    onPortrait: (Boolean) -> Unit,
    onSteering: (Boolean) -> Unit,
    retryRead: () -> Unit,
    modifier: Modifier = Modifier,
    connection: ConnectionEditor = viewModel<WatchViewModel>().connection,
    library: MediaLibraryRepository = viewModel<WatchViewModel>().library,
    covers: CoverLoader = viewModel<WatchViewModel>().covers,
    onOrder: (VideoOrder) -> Unit = viewModel<WatchViewModel>()::selectOrder,
    onCheckOnStart: (Boolean) -> Unit = viewModel<WatchViewModel>()::setCheckOnStart,
    playback: PlaybackSession = viewModel<WatchViewModel>().playback,
    onCount: (PlayCount) -> Unit = viewModel<WatchViewModel>()::setPlayCount,
    onAutoHide: (Boolean) -> Unit = viewModel<WatchViewModel>()::setAutoHide,
    onResumePlayback: (Boolean) -> Unit = viewModel<WatchViewModel>()::setResumePlayback,
    onShuffle: (Boolean) -> Unit = viewModel<WatchViewModel>()::setShuffle,
    onLoop: (Boolean) -> Unit = viewModel<WatchViewModel>()::setLoop,
    onAutoResume: (Boolean) -> Unit = viewModel<WatchViewModel>()::setAutoResume,
    storageActions: StorageActions = viewModel<WatchViewModel>().storageActions,
    persistQuota: suspend (Long) -> Unit = viewModel<WatchViewModel>()::persistQuota,
    persistLimit: suspend (com.blitzfeng.blitzwatch.playback.CacheLimit) -> Unit = viewModel<WatchViewModel>()::persistLimit,
    nas: NasWatch = viewModel<WatchViewModel>().nas,
    selectShorts: (Boolean) -> Unit = viewModel<WatchViewModel>()::selectShorts,
) {
    val controller = rememberNavController()
    val configurePersonal: () -> Unit = { controller.navigate("personal") { launchSingleTop = true } }
    val configureNas: () -> Unit = { controller.navigate("nas") { launchSingleTop = true } }
    val vps by connection.state.collectAsStateWithLifecycle()
    val home = state.settings?.homeShorts == true
    val media = if (home) nas.shorts.library else library
    val session = if (home) nas.shorts.playback else playback
    val art = if (home) nas.shorts.covers else covers
    val observed by key(media) { media.state.collectAsStateWithLifecycle() }
    val cloud = if (home) ConnectionState(Step.IDLE, observed.scope) else vps
    val local = when {
        observed.scope != cloud.saved -> LibraryState(loading = true)
        home && (observed.loginRequired || observed.problem == Problem.DENIED) ->
            observed.copy(revision = null, count = null)
        else -> observed
    }
    media.sync?.let { SyncLifecycle(it) }
    val configureVps: () -> Unit = { controller.navigate("connection") { launchSingleTop = true } }
    val configure = if (home) configureNas else configureVps
    val refresh = if (local.loginRequired) configure else media::refresh
    OfflineHost(session.copies as? com.blitzfeng.blitzwatch.data.library.OfflineRepository, media, local) {
        NavHost(
            navController = controller,
            startDestination = "home",
            modifier = modifier,
            enterTransition = { EnterTransition.None },
            exitTransition = { ExitTransition.None },
        ) {
            composable("home") { entry ->
                val messages = remember(home, cloud.saved) { SnackbarHostState() }
                val orderError = listOf(Preference.SHORTS, Preference.ORDER).firstOrNull { it in state.failed }
                    ?.let(state::notice)
                LaunchedEffect(orderError) {
                    if (orderError != null) messages.showSnackbar(orderError)
                }
                val revision = local.revision?.takeUnless { local.loginRequired }
                val store = media.viewing
                val point by key(revision?.localId, local.session) {
                    produceState<PlaybackPoint?>(null) {
                        if (revision != null) {
                            store.flush()
                            store.observe(revision.localId).catch { messages.showSnackbar("读取续播进度失败") }
                                .collect { value = it }
                        }
                    }
                }
                fun launch(request: Selection) {
                    if (entry.lifecycle.currentState != Lifecycle.State.RESUMED ||
                        media.state.value.session != request.session || media.state.value.revision != request.revision ||
                        media.state.value.loginRequired || controller.currentBackStackEntry !== entry) return
                    session.open(request)
                    controller.navigate("playback") { launchSingleTop = true }
                }
                LifecycleResumeEffect(session, lifecycleOwner = entry) {
                    onPauseOrDispose { session.cancelStartup() }
                }
                LaunchedEffect(entry, media, cloud.saved, cloud.step, local.loading, revision, state.settings?.autoResume, local.loginRequired) {
                    if (home && local.scope == null || session.startupDecided || cloud.step == Step.RESTORE || local.loading || state.settings == null)
                        return@LaunchedEffect
                    entry.lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
                    if (state.readFailed || !state.settings.autoResume || revision == null || cloud.step != Step.IDLE) {
                        session.cancelStartup()
                        return@LaunchedEffect
                    }
                    store.flush()
                    val saved = runCatching { store.observe(revision.localId).first() }.getOrNull()
                    val valid = saved != null && saved.intent in listOf(PlayIntent.PAUSED, PlayIntent.PLAY) &&
                        (saved.matches(runCatching { media.film(revision, saved.videoId)?.asset }.getOrNull()) ||
                            saved.matches(runCatching { session.copies.find(revision, saved.videoId)?.film?.asset }.getOrNull()))
                    if (session.startupDecided || media.state.value.revision != revision ||
                        media.state.value.loginRequired || !home && connection.state.value.saved != revision.scope) return@LaunchedEffect
                    session.cancelStartup()
                    if (saved != null && valid) {
                        launch(Selection(revision, local.session, VideoQuery(), saved.videoId, saved, cold = true))
                    } else if (saved != null && saved.intent != PlayIntent.ENDED) {
                        messages.showSnackbar("上次播放已中断，请手动继续或选择其他作品")
                    }
                }
                LaunchedEffect(entry, cloud.saved, media) {
                    val scope = cloud.saved ?: return@LaunchedEffect
                    entry.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        media.state.collect { item ->
                            if (item.added > 0) {
                                val count = media.consumeAdded(scope)
                                if (count > 0) messages.showSnackbar("已更新，新增 $count 条视频")
                            }
                        }
                    }
                }
                Box(Modifier.pointerInput(session) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        session.cancelStartup()
                    }
                }) {
                    val returned = remember(entry, media, local.scope) { entry.savedStateHandle.remove<String>("played") }
                    val saved = point
                    HomeScreen(display.car, cloud, configure, local, refresh, media, art,
                        state.settings?.order ?: VideoOrder.DOWNLOADED, {
                            if (state.writable) onOrder(it)
                        }, returned, ::launch, nas = nas, configureNas = configureNas,
                        homeShorts = home, selectShorts = selectShorts,
                        onAccess = if (vps.personalSite == null) configurePersonal else ({ selectShorts(true) }),
                        playNas = { controller.navigate("nas-playback") { launchSingleTop = true } },
                        resumeBar = {
                            if (revision != null && saved != null) {
                                ResumeBar(display.car, revision, store, art, saved, local.session) { id ->
                                    launch(Selection(revision, local.session, VideoQuery(), id ?: saved.videoId,
                                        saved, jump = id != null))
                                }
                            }
                        }, recentId = saved?.videoId, orderUnavailable = !state.writable, storage = { controller.navigate("storage") { launchSingleTop = true } }) {
                        controller.navigate("settings") { launchSingleTop = true }
                    }
                    SnackbarHost(messages, Modifier.align(Alignment.BottomCenter)
                        .padding(bottom = (if (display.car) 0.dp else 80.dp) +
                            (if (saved == null) 0.dp else 96.dp)))
                }
            }
            composable("personal") {
                PersonalAccessScreen(car = display.car, changed = {
                    playback.cancelStartup()
                    if (playback.active) playback.close()
                    nas.identityChanged()
                    connection.reload()
                }) { controller.popBackStack() }
            }
            composable("nas") {
                LaunchedEffect(nas) { nas.shorts.reset() }
                NasConfiguration(nas.connection, vps, configurePersonal) { controller.popBackStack() }
            }
            composable("nas-playback") {
                val familySession = nas.playback
                if (!familySession.active) {
                    LaunchedEffect(Unit) {
                        if (controller.currentDestination?.route == "nas-playback") controller.popBackStack()
                    }
                    return@composable
                }
                val family by nas.library.state.collectAsStateWithLifecycle()
                val exit: () -> Unit = {
                    familySession.close()
                    controller.popBackStack()
                }
                androidx.activity.compose.BackHandler(onBack = exit)
                CompositionLocalProvider(LocalOffline provides com.blitzfeng.blitzwatch.data.library.OfflineState(),
                    LocalDownload provides null, LocalRepository provides null) {
                    PlaybackScreen(familySession, display.car, WatchState(nas.settings), { nas.count = it }, exit,
                        nas.library.viewing, nas.covers, family.revision, { nas.shuffle = it }, { nas.loop = it }, null) {
                        exit()
                        configureNas()
                    }
                }
            }
            composable("playback") {
                val restoredWithoutSession = remember { !session.active }
                if (restoredWithoutSession) {
                    LaunchedEffect(Unit) {
                        if (controller.currentDestination?.route == "playback") controller.popBackStack()
                    }
                    return@composable
                }
                val exit: () -> Unit = {
                    if (session.active) {
                        if (session.frame) controller.previousBackStackEntry?.savedStateHandle?.set("played", session.turn?.id)
                        session.close()
                        controller.popBackStack()
                    }
                }
                androidx.activity.compose.BackHandler(onBack = exit)
                PlaybackScreen(session, display.car, state, onCount, exit, media.viewing, art, local.revision,
                    onShuffle, onLoop, if (local.loginRequired) null else local.revision?.let {
                        remember(media, it, local.session) { media.playlists(it, local.session) }
                    }) {
                    exit()
                    configure()
                }
            }
            composable("storage") { entry ->
                val backLabel = remember(entry) {
                    if (controller.previousBackStackEntry?.destination?.route == "home") "返回离线页" else "返回设置"
                }
                key(local.session, local.revision, local.loginRequired) {
                    // 空间统计包含 VPS 已离线文件，家庭来源仍不提供离线操作。
                    CompositionLocalProvider(LocalRepository provides
                        (playback.copies as? com.blitzfeng.blitzwatch.data.library.OfflineRepository)) {
                        CacheScreen(session.cache, art, session.cache.carDevice, !state.readFailed,
                            storageActions, persistLimit, persistQuota, backLabel) {
                            controller.popBackStack()
                        }
                    }
                }
            }
            composable("sync") {
                key(local.session, local.revision, local.loginRequired) {
                    SyncScreen(display.car, media, local, art, if (home) configurePersonal else configure) { controller.popBackStack() }
                }
            }
            composable("history") {
                HistoryScreen(local, media.viewing, art) { controller.popBackStack() }
            }
            composable("connection") {
                ConnectionScreen(vps, connection, display.car, configureNas, configurePersonal) { controller.popBackStack() }
            }
            settingsRoutes(controller, state.settings?.steeringEnabled == true && !state.readFailed) { titleModifier ->
                SettingsScreen(
                    state, display, onLayout, onAppearance, retryRead,
                    portrait, onPortrait, onSteering,
                    cloud = vps, onConfigure = configureVps,
                    library = local, media = media, onCheckOnStart = onCheckOnStart,
                    onBack = { controller.popBackStack() },
                    titleModifier = titleModifier,
                    onCount = onCount, onResumePlayback = onResumePlayback, onAutoHide = onAutoHide,
                    onShuffle = onShuffle, onLoop = onLoop, onAutoResume = onAutoResume,
                    nas = configureNas, personal = configurePersonal,
                    sync = { controller.navigate("sync") { launchSingleTop = true } },
                    history = { controller.navigate("history") { launchSingleTop = true } },
                    storage = { controller.navigate("storage") { launchSingleTop = true } },
                )
            }
        }
    }
}
