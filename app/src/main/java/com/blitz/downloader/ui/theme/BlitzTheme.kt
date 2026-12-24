package com.blitz.downloader.ui.theme

import androidx.compose.runtime.Composable
import com.blitzfeng.core.designsystem.BlitzLightColorScheme
import com.blitzfeng.core.designsystem.BlitzTheme as SharedBlitzTheme

/** 与原设置内容保持固定浅色，系统日夜及东看看偏好均不改变 Compose 配色。 */
@Composable
fun BlitzTheme(content: @Composable () -> Unit) {
    SharedBlitzTheme(colorScheme = BlitzLightColorScheme, content = content)
}
