package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.blitzfeng.blitzwatch.playback.ProbeScreen

internal fun NavGraphBuilder.settingsRoutes(
    controller: NavHostController,
    steeringEnabled: Boolean,
    content: @Composable (Modifier) -> Unit,
) {
    composable("settings") {
        fun open() = controller.navigate("key-check") { launchSingleTop = true }
        content(
            Modifier.pointerInput(controller) { detectTapGestures(onLongPress = { open() }) }
                .semantics { onLongClick("按键检测") { open(); true } },
        )
    }
    composable("key-check") {
        ProbeScreen(steeringEnabled, onBack = { controller.popBackStack() })
    }
}
