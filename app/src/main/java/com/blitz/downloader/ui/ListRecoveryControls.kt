package com.blitz.downloader.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import com.blitz.downloader.databinding.FragmentListDownloadBinding
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitz.downloader.viewmodel.ListDownloadViewModel
import com.blitz.downloader.viewmodel.ListRecoveryPanel

/** 离线面板与悬浮入口共用同一任务状态及操作。 */
internal fun FragmentListDownloadBinding.bindListRecoveryControls(vm: ListDownloadViewModel, grant: () -> Unit, review: () -> Unit) {
    val details: @Composable (ListRecoveryPanel) -> Unit = { panel ->
        ListRecoveryControls(panel, grant, { vm.prepareRecovery(rescan = true) }, vm::retryRecoveryPage, review, vm::stopBackgroundMatch)
    }
    recoveryPanel.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
    recoveryPanel.setContent {
        val panel = vm.uiState.collectAsState().value.recovery
        if (panel.enabled) BlitzTheme { details(panel) }
    }
    recoveryFloatingAction.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
    recoveryFloatingAction.setContent {
        val panel = vm.uiState.collectAsState().value.recovery
        BlitzTheme { RecoveryFloatingAction(panel, vm::matchBrowsedPages, details) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ListRecoveryControls(panel: ListRecoveryPanel, grant: () -> Unit, scan: () -> Unit,
                                 retry: () -> Unit, review: () -> Unit, stop: () -> Unit) {
    val result = panel.totals
    val summary = result?.let { "第 ${panel.page} 页完成，共 ${panel.total} 条。新增 ${it.added}，已存在 ${it.existing}（补全 ${it.updated}），已确认待写回 ${it.confirmed}，待复核 ${it.review}，未匹配 ${it.unmatched}，略过 ${it.skipped}。" }
    if (!panel.enabled && !panel.backgroundActive) {
        if (summary != null) Text(summary)
        return
    }
    val message = when {
        panel.error != null -> panel.error
        panel.preparing -> "正在准备本地索引…"
        panel.writing -> "第 ${panel.page} 页正在备份并写入数据库…"
        summary != null -> summary
        panel.page > 0 -> "第 ${panel.page} 页，已匹配 ${panel.processed} / ${panel.total}"
        panel.cachedPages == 0 -> "暂无已加载的作品页。请关闭恢复模式，在作者 Posts、喜欢、收藏或指定收藏夹加载所需页，再开启后台匹配。"
        panel.backgroundActive -> "正在后台匹配已加载的作品页，可继续浏览。"
        else -> "已处理当前列表的缓存页。关闭恢复模式可继续浏览。"
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Text(message, style = MaterialTheme.typography.bodyMedium)
        if (panel.preparing || panel.writing) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (panel.total > 0 && result == null && panel.error == null) {
            LinearProgressIndicator(progress = { panel.processed.toFloat() / panel.total }, modifier = Modifier.fillMaxWidth())
        }
        if (panel.cachedPages > panel.page && panel.page > 0) {
            Text("另有 ${panel.cachedPages - panel.page} 页等待匹配", style = MaterialTheme.typography.bodySmall)
        }
        FlowRow {
            if (!panel.preparing && (panel.page == 0 || panel.error != null || result != null)) {
                if (!panel.ready) TextButton(onClick = grant) { Text("授权目录") }
                TextButton(onClick = scan) { Text("重新扫描") }
                TextButton(onClick = review) { Text("失联记录") }
            }
            if (panel.backgroundActive) TextButton(onClick = stop) { Text("停止匹配") }
            if (panel.canRetry) Button(onClick = retry) { Text("重试本页") }
        }
    }
}
