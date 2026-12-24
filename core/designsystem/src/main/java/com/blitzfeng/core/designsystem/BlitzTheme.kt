package com.blitzfeng.core.designsystem

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** 与下载器 XML 同源的固定浅色方案。调用方显式选择配色，不读取系统或壁纸。 */
val BlitzLightColorScheme = lightColorScheme(
    primary = Color(0xFF667EEA),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDFE4FB),
    onPrimaryContainer = Color(0xFF1A2456),
    secondary = Color(0xFF4ECDC4),
    onSecondary = Color(0xFF00201D),
    secondaryContainer = Color(0xFFD3F3F0),
    onSecondaryContainer = Color(0xFF00201D),
    tertiary = Color(0xFFFFD166),
    onTertiary = Color(0xFF3D2E00),
    error = Color(0xFFEE5A64),
    onError = Color(0xFFFFFFFF),
    background = Color(0xFFF7F9FE),
    onBackground = Color(0xFF333333),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF333333),
    surfaceVariant = Color(0xFFE6E8F2),
    onSurfaceVariant = Color(0xFF666666),
    // 对话框容器用的就是它（M3 规范：surfaceContainerHigh）
    surfaceContainerHigh = Color(0xFFF1F3FC),
    outline = Color(0xFF9095A6),
    outlineVariant = Color(0xFFCBCEDA),
)

/** 两端共用 Material 3 默认字阶与圆角，页面通过 MaterialTheme 获取。 */
private val BlitzTypography = Typography()
private val BlitzShapes = Shapes()

object BlitzSpacing {
    val inline = 8.dp
    val cardGap = 12.dp
    val content = 16.dp
    val section = 24.dp
    val touchTarget = 48.dp
}

@Composable
fun BlitzTheme(
    colorScheme: ColorScheme,
    typography: Typography = BlitzTypography,
    shapes: Shapes = BlitzShapes,
    content: @Composable () -> Unit,
) {
    MaterialTheme(colorScheme = colorScheme, typography = typography, shapes = shapes, content = content)
}
