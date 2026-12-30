package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.blitzfeng.blitzwatch.data.connection.SyncIssue
import com.blitzfeng.blitzwatch.data.connection.localPlaylists
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.flow.catch

internal data class SettingsSync(
    val local: LibraryState,
    val status: SyncStatus?,
    private val snapshot: ListTotals?,
    val readFailed: Boolean = false,
) {
    val isolated = snapshot?.isolated == true || status?.issue == SyncIssue.SPACE
    val totals = snapshot?.takeUnless { isolated || readFailed }
    val needsLogin = local.loginRequired || status?.issue == SyncIssue.LOGIN
    val busy = local.busy || !status?.stage.isNullOrEmpty()
    val enabled = local.scope != null && !busy && !local.loginRequired
    val mediaText = when {
        local.loginRequired -> local.problem!!.hint
        local.busy || local.problem != null -> local.description
        local.checked -> "检查完成 · " + local.description
        else -> "本次尚未检查 · " + local.description
    }
    val stage = when {
        isolated -> SyncIssue.SPACE.hint
        local.loginRequired -> "请重新登录"
        local.revision == null -> "等待可用视频库"
        readFailed -> "读取列表统计失败，请返回后重试"
        !status?.stage.isNullOrEmpty() -> status.stage
        status?.issue != null -> status.issue.hint
        status?.result != null -> status.result
        totals?.latest != null -> "上次记录 · ${totals.latest}"
        else -> "等待检查"
    }
    val counts = totals?.let {
        "${it.total} 张列表 · ${it.pending} 项待同步" +
            if (it.conflicts > 0) " · ${it.conflicts} 个冲突副本" else ""
    } ?: "数量与待办待查"
    val last = totals?.let { "上次成功 " + (it.success?.let(::syncTime) ?: "暂无") } ?: "上次成功待查"
    val summary = buildList {
        add("视频资料 · $mediaText")
        add("列表与回收站 · $stage")
        add(counts)
        add(last)
        totals?.backup?.takeIf { it.isNotBlank() }?.let(::add)
    }.joinToString("\n")
}

internal fun LibraryState.currentStatus(status: SyncStatus?) = status?.takeIf {
    !loginRequired && revision?.scope == scope && revision?.localId == it.id && session == it.session
}

internal fun ConnectionState.savedSummary(local: LibraryState) = when {
    locked -> "授权读取失败，请重新登录 OpenList"
    saved == null -> "$summary\n列表权限未检测"
    local.scope != saved || local.loading -> "$summary\n正在读取本机视频库"
    local.loginRequired -> "$summary\n请重新登录"
    local.checking -> "$summary\n正在检查"
    local.problem != null -> "$summary\n${local.problem.hint}"
    local.checked -> "$summary\n视频库可读"
    else -> "$summary\n已保存，本次尚未检查"
}

@Composable
internal fun rememberSettingsSync(media: MediaLibraryRepository, local: LibraryState): SettingsSync =
    key(media, local.session, local.revision, local.loginRequired) {
        val status = local.currentStatus(media.sync?.state?.collectAsStateWithLifecycle()?.value)
        val rev = local.revision?.takeIf { it.scope == local.scope && !local.loginRequired }
        var failed by remember { mutableStateOf(false) }
        val totals = rev?.let {
            remember { media.syncDao().totals(it.localId).catch { failed = true } }
                .collectAsStateWithLifecycle(null).value
        }
        SettingsSync(local, status, totals, failed)
    }

@Composable
internal fun SyncButton(car: Boolean, media: MediaLibraryRepository, sync: SettingsSync) {
    if (sync.local.scope == null) return
    Button({
        val now = media.state.value
        if (now == sync.local && !now.busy && !now.loginRequired &&
            now.currentStatus(media.sync?.state?.value)?.stage.isNullOrEmpty()) {
            media.refresh()
            media.sync?.trigger("立即同步")
        }
    }, Modifier.widthIn(max = if (car) 960.dp else 560.dp).fillMaxWidth()
        .padding(horizontal = BlitzSpacing.content, vertical = BlitzSpacing.inline)
        .heightIn(min = BlitzSpacing.touchTarget), enabled = sync.enabled) {
        Text(when {
            sync.busy -> "同步中…"
            sync.local.loginRequired -> "请先重新登录"
            sync.local.scope.localPlaylists -> "刷新视频资料"
            sync.local.problem != null || sync.status?.issue != null -> "重试 · 立即同步"
            else -> "立即同步"
        })
    }
}
