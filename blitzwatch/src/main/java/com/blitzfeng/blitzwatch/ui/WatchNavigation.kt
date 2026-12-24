package com.blitzfeng.blitzwatch.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.runtime.Composable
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
    retryRead: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val controller = rememberNavController()
    NavHost(
        navController = controller,
        startDestination = "home",
        modifier = modifier,
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
    ) {
        composable("home") {
            HomeScreen(display.car) {
                controller.navigate("settings") { launchSingleTop = true }
            }
        }
        composable("settings") {
            SettingsScreen(
                state, display, onLayout, onAppearance, retryRead,
                onBack = { controller.popBackStack() },
            )
        }
    }
}
