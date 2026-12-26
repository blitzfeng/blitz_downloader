package com.blitzfeng.blitzwatch.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.runtime.Composable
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
) {
    val controller = rememberNavController()
    val cloud by connection.state.collectAsStateWithLifecycle()
    val observed by library.state.collectAsStateWithLifecycle()
    val local = observed.takeIf { it.scope == cloud.saved } ?: LibraryState(loading = true)
    library.sync?.let { SyncLifecycle(it) }
    val configure: () -> Unit = { controller.navigate("connection") { launchSingleTop = true } }
    val refresh = if (local.loginRequired) configure else library::refresh
    OfflineHost(playback.copies as? com.blitzfeng.blitzwatch.data.library.OfflineRepository, library, local) {
        NavHost(
            navController = controller,
            startDestination = "home",
            modifier = modifier,
            enterTransition = { EnterTransition.None },
            exitTransition = { ExitTransition.None },
        ) {
            composable("home") { entry ->
                val messages = remember(cloud.saved) { SnackbarHostState() }
                val orderError = state.notice(Preference.ORDER)?.takeIf { Preference.ORDER in state.failed }
                LaunchedEffect(orderError) {
                    if (orderError != null) messages.showSnackbar(orderError)
                }
                val revision = local.revision?.takeUnless { local.loginRequired }
                val store = library.viewing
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
                        library.state.value.session != request.session || controller.currentBackStackEntry !== entry) return
                    playback.open(request)
                    controller.navigate("playback") { launchSingleTop = true }
                }
                LifecycleResumeEffect(playback, lifecycleOwner = entry) {
                    onPauseOrDispose { playback.cancelStartup() }
                }
                LaunchedEffect(entry, cloud.saved, cloud.step, local.loading, revision, state.settings?.autoResume, local.loginRequired) {
                    if (playback.startupDecided || cloud.step == Step.RESTORE || local.loading || state.settings == null)
                        return@LaunchedEffect
                    entry.lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
                    if (state.readFailed || !state.settings.autoResume || revision == null || cloud.step != Step.IDLE) {
                        playback.cancelStartup()
                        return@LaunchedEffect
                    }
                    store.flush()
                    val saved = runCatching { store.observe(revision.localId).first() }.getOrNull()
                    val valid = saved != null && saved.intent in listOf(PlayIntent.PAUSED, PlayIntent.PLAY) &&
                        (saved.matches(runCatching { library.film(revision, saved.videoId)?.asset }.getOrNull()) ||
                            saved.matches(runCatching { playback.copies.find(revision, saved.videoId)?.film?.asset }.getOrNull()))
                    if (playback.startupDecided || library.state.value.revision != revision ||
                        library.state.value.loginRequired || connection.state.value.saved != revision.scope) return@LaunchedEffect
                    playback.cancelStartup()
                    if (saved != null && valid) {
                        launch(Selection(revision, local.session, VideoQuery(), saved.videoId, saved, cold = true))
                    } else if (saved != null && saved.intent != PlayIntent.ENDED) {
                        messages.showSnackbar("上次播放已中断，请手动继续或选择其他作品")
                    }
                }
                LaunchedEffect(entry, cloud.saved, library) {
                    val scope = cloud.saved ?: return@LaunchedEffect
                    entry.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        library.state.collect { item ->
                            if (item.added > 0) {
                                val count = library.consumeAdded(scope)
                                if (count > 0) messages.showSnackbar("已更新，新增 $count 条视频")
                            }
                        }
                    }
                }
                Box(Modifier.pointerInput(playback) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        playback.cancelStartup()
                    }
                }) {
                    val returned = remember(entry) { entry.savedStateHandle.remove<String>("played") }
                    val saved = point
                    HomeScreen(display.car, cloud, configure, local, refresh, library, covers,
                        state.settings?.order ?: VideoOrder.DOWNLOADED, {
                            if (state.writable) onOrder(it)
                        }, returned, ::launch,
                        resumeBar = {
                            if (revision != null && saved != null) {
                                ResumeBar(display.car, revision, store, covers, saved, local.session) { id ->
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
            composable("playback") {
                val restoredWithoutSession = remember { !playback.active }
                if (restoredWithoutSession) {
                    LaunchedEffect(Unit) {
                        if (controller.currentDestination?.route == "playback") controller.popBackStack()
                    }
                    return@composable
                }
                val exit: () -> Unit = {
                    if (playback.active) {
                        if (playback.frame) controller.previousBackStackEntry?.savedStateHandle?.set("played", playback.turn?.id)
                        playback.close()
                        controller.popBackStack()
                    }
                }
                androidx.activity.compose.BackHandler(onBack = exit)
                PlaybackScreen(playback, display.car, state, onCount, exit, library.viewing, covers, local.revision,
                    onShuffle, onLoop, if (local.loginRequired) null else local.revision?.let {
                        remember(library, it, local.session) { library.playlists(it, local.session) }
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
                    CacheScreen(playback.cache, covers, playback.cache.carDevice, !state.readFailed,
                        storageActions, persistLimit, persistQuota, backLabel) {
                        controller.popBackStack()
                    }
                }
            }
            composable("sync") {
                key(local.session, local.revision, local.loginRequired) {
                    SyncScreen(display.car, library, local, covers, configure) { controller.popBackStack() }
                }
            }
            composable("history") {
                HistoryScreen(local, library.viewing, covers) { controller.popBackStack() }
            }
            composable("connection") {
                ConnectionScreen(cloud, connection, display.car) { controller.popBackStack() }
            }
            settingsRoutes(controller, state.settings?.steeringEnabled == true && !state.readFailed) { titleModifier ->
                SettingsScreen(
                    state, display, onLayout, onAppearance, retryRead,
                    portrait, onPortrait, onSteering,
                    cloud = cloud, onConfigure = configure,
                    library = local, media = library, onCheckOnStart = onCheckOnStart,
                    onBack = { controller.popBackStack() },
                    titleModifier = titleModifier,
                    onCount = onCount, onResumePlayback = onResumePlayback, onAutoHide = onAutoHide,
                    onShuffle = onShuffle, onLoop = onLoop, onAutoResume = onAutoResume,
                    sync = { controller.navigate("sync") { launchSingleTop = true } },
                    history = { controller.navigate("history") { launchSingleTop = true } },
                    storage = { controller.navigate("storage") { launchSingleTop = true } },
                )
            }
        }
    }
}
