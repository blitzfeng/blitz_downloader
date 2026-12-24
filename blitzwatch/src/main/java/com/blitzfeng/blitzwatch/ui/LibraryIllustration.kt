package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale

/** 空库的装饰图。沿用当前主题的图标、选中底与主操作色。 */
@Composable
internal fun LibraryIllustration(modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Canvas(modifier.aspectRatio(200f / 136f)) {
        scale(size.width / 200f, pivot = Offset.Zero) {
            drawOval(colors.secondary.copy(alpha = 0.09f), Offset(30f, 118f), Size(140f, 12f))
            drawCircle(colors.secondaryContainer.copy(alpha = 0.45f), 58f, Offset(100f, 60f))
            drawCircle(colors.secondary.copy(alpha = 0.5f), 3f, Offset(25f, 86f))
            drawCircle(colors.secondaryContainer, 4f, Offset(172f, 33f))
            for ((x, y) in listOf(34f to 36f, 177f to 91f)) {
                drawLine(colors.secondary, Offset(x, y - 5), Offset(x, y + 5), strokeWidth = 2f)
                drawLine(colors.secondary, Offset(x - 5, y), Offset(x + 5, y), strokeWidth = 2f)
            }
            val folder = Path().apply {
                moveTo(43f, 52f)
                quadraticTo(43f, 41f, 54f, 41f)
                lineTo(81f, 41f)
                lineTo(93f, 54f)
                lineTo(145f, 54f)
                quadraticTo(156f, 54f, 156f, 65f)
                lineTo(150f, 111f)
                lineTo(50f, 111f)
                close()
            }
            drawPath(folder, colors.secondary)
            rotate(10f, Offset(108f, 64f)) {
                drawRoundRect(colors.surface, Offset(69f, 23f), Size(78f, 85f), CornerRadius(10f))
                drawRoundRect(colors.secondaryContainer, Offset(75f, 29f), Size(66f, 73f), CornerRadius(6f))
                drawCircle(colors.secondary, 6f, Offset(125f, 44f))
                drawPath(Path().apply {
                    moveTo(75f, 65f)
                    lineTo(95f, 43f)
                    lineTo(112f, 59f)
                    lineTo(123f, 53f)
                    lineTo(141f, 69f)
                    lineTo(141f, 90f)
                    lineTo(75f, 90f)
                    close()
                }, colors.secondary.copy(alpha = 0.5f))
            }
            val front = Path().apply {
                moveTo(40f, 75f)
                quadraticTo(38f, 64f, 50f, 64f)
                lineTo(150f, 64f)
                quadraticTo(162f, 64f, 160f, 75f)
                lineTo(154f, 111f)
                quadraticTo(152f, 121f, 141f, 121f)
                lineTo(59f, 121f)
                quadraticTo(48f, 121f, 46f, 111f)
                close()
            }
            drawPath(front, Brush.linearGradient(
                listOf(colors.secondaryContainer, colors.primary, colors.secondary),
                Offset(20f, 34f), Offset(128f, 128f),
            ))
            drawPath(Path().apply {
                moveTo(93f, 83f)
                quadraticTo(93f, 80f, 96f, 82f)
                lineTo(112f, 91f)
                quadraticTo(115f, 93f, 112f, 95f)
                lineTo(96f, 104f)
                quadraticTo(93f, 106f, 93f, 103f)
                close()
            }, colors.onPrimary)
        }
    }
}
