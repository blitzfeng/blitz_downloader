package com.blitzfeng.blitzwatch.ui

import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import com.blitzfeng.core.designsystem.BlitzTheme

// primary 用于主操作，secondary 与 secondaryContainer 共同表达导航选择。
internal val WatchDark = darkColorScheme(
    background = Color(0xFF10131B),
    onBackground = Color(0xFFF0F3FF),
    surface = Color(0xFF1B2130),
    surfaceContainer = Color(0xFF293247),
    surfaceContainerHigh = Color(0xFF1B2130),
    onSurface = Color(0xFFF0F3FF),
    onSurfaceVariant = Color(0xFFABB6CC),
    primary = Color(0xFFAFBEFD),
    onPrimary = Color(0xFF182453),
    secondary = Color(0xFFB5C4FF),
    secondaryContainer = Color(0xFF303F74),
    onSecondaryContainer = Color(0xFFB5C4FF),
    outlineVariant = Color(0xFF323A4F),
)

internal val WatchLight = lightColorScheme(
    background = Color(0xFFF6F8FC),
    onBackground = Color(0xFF151B2E),
    surface = Color.White,
    surfaceContainer = Color(0xFFE9EDF7),
    surfaceContainerHigh = Color.White,
    onSurface = Color(0xFF151B2E),
    onSurfaceVariant = Color(0xFF535F77),
    primary = Color(0xFF495EE8),
    onPrimary = Color.White,
    secondary = Color(0xFF4056CE),
    secondaryContainer = Color(0xFFE0E7FF),
    onSecondaryContainer = Color(0xFF4056CE),
    outlineVariant = Color(0xFFDDE3F1),
)

@Composable
internal fun WatchTheme(dark: Boolean, content: @Composable () -> Unit) {
    BlitzTheme(colorScheme = if (dark) WatchDark else WatchLight, content = content)
}

@Composable
internal fun ComponentActivity.WatchSystemBars(dark: Boolean) {
    DisposableEffect(this, dark) {
        // API 24–25 导航栏只能显示浅色图标，使用不透明深底保证可读。
        val style = if (dark) SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        else SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.BLACK)
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        onDispose { }
    }
}
