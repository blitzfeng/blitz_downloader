package com.blitzfeng.blitzwatch.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable

@Suppress("UNUSED_PARAMETER")
internal fun NavGraphBuilder.settingsRoutes(
    controller: NavHostController,
    steeringEnabled: Boolean,
    content: @Composable (Modifier) -> Unit,
) {
    composable("settings") { content(Modifier) }
}
