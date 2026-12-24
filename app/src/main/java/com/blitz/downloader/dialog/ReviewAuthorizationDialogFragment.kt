package com.blitz.downloader.dialog

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentManager

internal class ReviewAuthorizationDialogFragment : ComposeDialogFragment() {
    companion object {
        const val RESULT = "threshold.review.authorization"
        const val LIMIT = "limit"
        const val PERMISSION = "permission"

        fun show(manager: FragmentManager, permission: String, limit: Int) {
            if (manager.isStateSaved || manager.findFragmentByTag(RESULT) != null) return
            ReviewAuthorizationDialogFragment().apply {
                arguments = bundleOf(PERMISSION to permission, LIMIT to limit)
            }.show(manager, RESULT)
        }
    }

    @Composable
    override fun DialogContent() {
        var limit by rememberSaveable { mutableIntStateOf(requireArguments().getInt(LIMIT)) }
        Column {
            DialogHeadline("授权 OpenAI 自动复核")
            Spacer(Modifier.height(16.dp))
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CompositionLocalProvider(
                    LocalTextStyle provides MaterialTheme.typography.bodyMedium,
                    LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant,
                ) {
                    Text("仅复核开启后新分析的动态临界作品，包括已建议夯和未建议夯两侧。审美临界交给人工。OpenAI 会接收完整 MP4，可能含音轨。")
                    RetentionNotice("门槛主视频 · 长期保存",
                        "学习和复核共用「刚达标」和「略低」两条主视频，不自动过期。最后一处引用移除或更换后自动清理，也可在云端资料管理中移除。")
                    RetentionNotice("当前待复核作品 · 用完即删",
                        "复核结束立即请求删除。若删除失败，当前作品会在上传后 1 小时自动过期。")
                    HorizontalDivider()
                    Text("gpt-6.3-astra 可能多次读取并额外计费。条数上限不限制费用。关闭后停止待发请求，已发请求可能计费。")
                }
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LimitButton(increase = false, enabled = limit > 1) { limit-- }
                        Text("每批最多 $limit 条", Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                        LimitButton(increase = true, enabled = limit < 100) { limit++ }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            DialogActions {
                TextButton(onClick = { dismiss() }) { Text("取消") }
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    parentFragmentManager.setFragmentResult(RESULT, bundleOf(
                        PERMISSION to requireArguments().getString(PERMISSION), LIMIT to limit,
                    ))
                    dismiss()
                }) { Text("同意并开启") }
            }
        }
    }
}

@Composable
private fun RetentionNotice(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        Text(body)
    }
}

@Composable
private fun LimitButton(increase: Boolean, enabled: Boolean, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(48.dp).semantics {
            contentDescription = if (increase) "增加每批复核条数" else "减少每批复核条数"
        },
    ) {
        val color = LocalContentColor.current
        Canvas(Modifier.size(16.dp)) {
            val stroke = 2.dp.toPx()
            drawLine(color, Offset(0f, center.y), Offset(size.width, center.y), stroke, StrokeCap.Round)
            if (increase) drawLine(color, Offset(center.x, 0f), Offset(center.x, size.height), stroke, StrokeCap.Round)
        }
    }
}
