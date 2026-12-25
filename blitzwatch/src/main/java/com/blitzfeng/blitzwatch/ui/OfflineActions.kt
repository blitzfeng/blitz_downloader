package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.data.library.OfflineCommand.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsSwitchRow

internal val LocalRepository = compositionLocalOf<OfflineRepository?> { null }
internal val LocalOffline = compositionLocalOf { OfflineState() }
internal val LocalDownload = compositionLocalOf<((HomeVideo) -> Unit)?> { null }

@Composable
internal fun AutoOffline(checked: Boolean, change: (Boolean) -> Unit) {
    SettingsSwitchRow("本机自动离线", "联网且空间充足时下载列表视频，仅对这台设备生效", checked, onCheckedChange = change)
}

@Composable
internal fun OfflineHost(
    repo: OfflineRepository?, library: MediaLibraryRepository, local: LibraryState, content: @Composable () -> Unit,
) {
    val state = repo?.state?.collectAsStateWithLifecycle()?.value?.takeIf { it.access?.valid(local) == true }
    var selected by remember(local.revision, local.session, local.loginRequired) { mutableStateOf<HomeVideo?>(null) }
    val open: ((HomeVideo) -> Unit)? = if (repo == null) null else { video -> selected = video }
    CompositionLocalProvider(LocalRepository provides repo, LocalOffline provides (state ?: OfflineState()), LocalDownload provides open, content = content)
    val video = selected ?: return
    val access = state?.access
    val close = { selected = null }
    if (repo == null || access == null) {
        WatchSheet("离线视频", close) { Text("正在读取本机任务…") }
        return
    }
    val id = video.videoId
    val task = state.tasks[id]
    val copy = state.files[id]
    val asset by produceState<Asset?>(null, access, id) {
        value = runCatching { library.film(access.revision, id)?.asset }.getOrNull()
    }
    var confirm by remember(id, task?.token, copy?.token) { mutableStateOf<OfflineCommand?>(null) }
    fun send(command: OfflineCommand) {
        repo.command(access, id, command, if (command == REMOVE) copy?.token else task?.token)
        confirm = null
        if (command == REMOVE || command == CANCEL) close()
    }
    WatchSheet("离线视频", close) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
            Text(video.description.ifBlank { video.author }, style = MaterialTheme.typography.titleMedium)
            state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (copy != null) Text("已离线 · ${capacity(copy.asset.size)}" + if (id in state.updates) " · 有新版" else "")
            if (task != null) {
                Text(task.error ?: task.status.label)
                LinearProgressIndicator({ task.written.toFloat() / task.asset.size }, Modifier.fillMaxWidth())
                Text("已下载 ${capacity(task.written)} / ${capacity(task.asset.size)} · 剩余 ${capacity(task.asset.size - task.written)}")
                if (!task.manual) TextButton({ send(DOWNLOAD) }) { Text("保留为手动下载") }
                when (task.status) {
                    DownloadStatus.FAILED, DownloadStatus.SPACE -> Button({ send(CONTINUE) }) { Text("重试") }
                    DownloadStatus.PAUSED -> Button({ send(CONTINUE) }) { Text("继续") }
                    else -> Button({ send(PAUSE) }) { Text("暂停") }
                }
                TextButton({ confirm = CANCEL }) { Text("取消下载") }
            } else if (copy == null || id in state.updates) {
                Text("原件大小 · ${capacity(asset?.size)}")
                if (id !in state.excluded) Text("下载到本机，清理播放缓存后仍可观看")
                if (id in state.excluded) Text("再次手动下载后恢复列表自动离线")
                Button({ send(DOWNLOAD) }, enabled = asset != null) {
                    Text(if (copy == null) "确认下载" else "更新")
                }
            }
            if (copy != null) TextButton({ confirm = REMOVE }) { Text("移除离线副本") }
            TextButton(close) { Text(if (task == null && copy == null) "取消" else "关闭") }
        }
    }
    confirm?.let { action ->
        val removing = action == REMOVE
        AlertDialog(onDismissRequest = { confirm = null },
            title = { Text(if (removing) "移除 1 条离线视频？" else "取消下载？") },
            text = { Text(if (removing) "将移除本机副本（${capacity(copy?.asset?.size)}）及更新任务。保留列表、网盘原件和其他设备的副本。再次手动下载前，不会自动下载此视频。"
                else "将清除这条任务及已下载的 ${capacity(task?.written)}，保留已有完整副本。") },
            confirmButton = { TextButton({ send(action) }) { Text(if (removing) "确认移除" else "确认取消", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ confirm = null }) { Text("返回") } })
    }
}
