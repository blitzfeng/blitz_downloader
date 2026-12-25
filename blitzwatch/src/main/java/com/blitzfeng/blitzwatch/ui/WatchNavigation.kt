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
) {
    val controller = rememberNavController()
    val cloud by connection.state.collectAsStateWithLifecycle()
    val observed by library.state.collectAsStateWithLifecycle()
    val local = observed.takeIf { it.scope == cloud.saved } ?: LibraryState(loading = true)
    val configure: () -> Unit = { controller.navigate("connection") { launchSingleTop = true } }
    val refresh = if (local.loginRequired) configure else library::refresh
    NavHost(
        navController = controller,
        startDestination = "home",
        modifier = modifier,
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
    ) {
        composable("home") { entry ->
            val messages = remember(cloud.saved) { SnackbarHostState() }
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
            Box {
                val returned = remember(entry) { entry.savedStateHandle.remove<String>("played") }
                HomeScreen(display.car, cloud, configure, local, refresh, library, covers,
                    state.settings?.order ?: VideoOrder.DOWNLOADED, onOrder, returned, { selection ->
                        playback.open(selection)
                        controller.navigate("playback") { launchSingleTop = true }
                    }) {
                    controller.navigate("settings") { launchSingleTop = true }
                }
                SnackbarHost(messages, Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = if (display.car) 0.dp else 80.dp))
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
            PlaybackScreen(playback, display.car, state, onCount, exit) {
                exit()
                configure()
            }
        }
        composable("connection") {
            ConnectionScreen(cloud, connection, display.car) { controller.popBackStack() }
        }
        settingsRoutes(controller, state.settings?.steeringEnabled == true && !state.readFailed) { titleModifier ->
            SettingsScreen(
                state, display, onLayout, onAppearance, retryRead,
                portrait, onPortrait, onSteering,
                cloud = cloud, onConfigure = configure,
                library = local, refresh = refresh, onCheckOnStart = onCheckOnStart,
                onBack = { controller.popBackStack() },
                titleModifier = titleModifier,
                onCount = onCount, onResumePlayback = onResumePlayback, onAutoHide = onAutoHide,
            )
        }
    }
}
