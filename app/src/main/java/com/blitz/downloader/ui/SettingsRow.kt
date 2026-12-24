package com.blitz.downloader.ui

import androidx.compose.runtime.Composable
import com.blitzfeng.core.designsystem.SettingsRow as SharedSettingsRow

@Composable
internal fun SettingsRow(title: String, summary: String, onClick: () -> Unit) {
    SharedSettingsRow(title, summary, onClick = onClick)
}
