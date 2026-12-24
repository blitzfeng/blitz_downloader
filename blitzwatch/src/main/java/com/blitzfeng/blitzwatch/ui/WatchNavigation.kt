package com.blitzfeng.blitzwatch.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.blitzfeng.blitzwatch.data.Appearance
import com.blitzfeng.blitzwatch.data.LayoutMode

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
) {
    val controller = rememberNavController()
    val cloud by connection.state.collectAsStateWithLifecycle()
    val configure: () -> Unit = { controller.navigate("connection") { launchSingleTop = true } }
    NavHost(
        navController = controller,
        startDestination = "home",
        modifier = modifier,
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
    ) {
        composable("home") {
            HomeScreen(display.car, cloud, configure) {
                controller.navigate("settings") { launchSingleTop = true }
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
                onBack = { controller.popBackStack() },
                titleModifier = titleModifier,
            )
        }
    }
}
