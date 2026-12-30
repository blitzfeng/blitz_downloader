package com.blitzfeng.blitzwatch.ui

import android.net.ConnectivityManager
import android.net.Network
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.blitzfeng.blitzwatch.R
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.blitzfeng.blitzwatch.data.connection.SyncIssue
import com.blitzfeng.blitzwatch.data.connection.personalShorts
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsRow
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.Date

internal fun syncTime(at: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(at))
internal val PlaylistSummary.expired get() = problem == SyncIssue.EXPIRED.name || deletedAt?.let { System.currentTimeMillis() >= it + 2592000000L } == true
internal val PlaylistSummary.syncLabel get() = when {
    renameRestore -> "恢复重名，请更名恢复原列表"
    problem != null -> SyncIssue.valueOf(problem).hint
    deleted && deletedAt != null -> if (expired) "预计已到期，请同步核对" else "可恢复至 " + syncTime(deletedAt + 2592000000L)
    pending > 0 -> "待同步"
    conflictOf != null -> "冲突副本"
    else -> "已同步"
}

@Composable
internal fun SyncLifecycle(coordinator: SyncCoordinator) {
    val manager = LocalContext.current.getSystemService(ConnectivityManager::class.java)
    LifecycleResumeEffect(coordinator) {
        coordinator.trigger("回到前台")
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var previous = manager?.activeNetwork
            override fun onAvailable(network: Network) {
                if (previous != network) coordinator.trigger("联网")
                previous = network
            }
            override fun onLost(network: Network) { previous = null }
        }
        val registered = runCatching { manager?.registerDefaultNetworkCallback(callback) }.isSuccess
        onPauseOrDispose {
            if (registered) runCatching { manager?.unregisterNetworkCallback(callback) }
        }
    }
}

@Composable
internal fun SyncScreen(car: Boolean, media: MediaLibraryRepository, local: LibraryState, covers: CoverLoader,
    configure: () -> Unit, close: () -> Unit) {
    val homeSync = local.scope?.personalShorts == true
    val sync = media.sync
    val summary = rememberSettingsSync(media, local)
    val rev = local.revision?.takeIf { summary.totals != null }
    val isolated = summary.isolated
    val home = rev?.let { rememberPlaylistHome(media, it, local.session, covers, remember { HomeFilters() }, null) }
    val records = key(rev, summary.totals?.binding) {
        rev?.let { remember { media.syncDao().history(it.localId) }.collectAsStateWithLifecycle(emptyList()).value }.orEmpty()
    }
    var correction by remember(home) { mutableStateOf<PlaylistSummary?>(null) }
    val fix = correction
    if (!isolated && home?.page != null) {
        PlaylistEditor(home, VideoQuery())
    }
    if (!isolated && home != null && fix != null) {
        val back = { correction = null }
        val restoring = fix.renameRestore
        var name by remember(fix) { mutableStateOf(if (restoring) fix.name else fix.name + "（另存）") }
        WatchSheet(if (restoring) "更名恢复原列表" else "核对本机编辑", back) {
            LazyColumn(Modifier.weight(1f, false)) {
                item {
                    Text("「${fix.name}」共 ${fix.count} 条")
                    if (restoring) Text("原名称已被占用。换个名称恢复原列表，保留成员顺序和之后的编辑。")
                    else Text("另存当前成员和顺序为新表，关闭自动离线。原表的待办将由新建操作替代，原表按服务结果显示。")
                    ListName(name) { name = it }
                    home.failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
            ListButtons(back, if (restoring) "更名恢复" else "确认另存", !home.busy) {
                home.submit {
                    if (restoring) home.store.correctRestore(fix.playlistId, fix.revision, name)
                    else home.store.preserve(fix.playlistId, fix.revision, name)
                    correction = null
                    sync?.trigger(if (restoring) "更名恢复" else "另存")
                }
            }
        }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = 960.dp).fillMaxWidth().padding(BlitzSpacing.inline),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(close, Modifier.size(BlitzSpacing.touchTarget)) {
                Icon(painterResource(R.drawable.ic_back), "返回设置")
            }
            Text(if (homeSync) "家庭 NAS 数据同步" else "数据同步", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        }
        val rows = home?.rows.orEmpty()

        LazyColumn(Modifier.widthIn(max = if (car) 960.dp else 560.dp).fillMaxWidth().weight(1f)
            .testTag("sync-content"), contentPadding = PaddingValues(BlitzSpacing.content),
            verticalArrangement = Arrangement.spacedBy(BlitzSpacing.section)) {
            item {
                SettingsGroup("视频资料", Modifier.fillMaxWidth(), singleChoice = false) {
                    Text(summary.mediaText, Modifier.fillMaxWidth().padding(BlitzSpacing.content),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
            item {
                SettingsGroup("自建列表与回收站", Modifier.fillMaxWidth(), singleChoice = false) {
                    Column(Modifier.fillMaxWidth().padding(BlitzSpacing.content),
                        verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                        Text(summary.stage,
                            color = if (summary.status?.issue != null || isolated) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.titleMedium)
                        Text(summary.counts, style = MaterialTheme.typography.bodyMedium)
                        Text(summary.last, style = MaterialTheme.typography.bodyMedium)
                        summary.totals?.backup?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodyMedium,
                                color = if (it == "服务备份失败") MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text("观看点、历史和离线文件仅保存在本机。", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (summary.needsLogin || isolated) item {
                TextButton(configure, Modifier.heightIn(min = BlitzSpacing.touchTarget)) { Text(if (isolated) "核对网盘配置" else "重新登录") }
            }
            item {
                Text(if (homeSync) "列表名称、成员顺序与回收站在启动、回到前台、联网或编辑后自动同步到家庭 NAS。立即同步也会检查视频资料。"
                    else "启动检查只更新视频资料（作品、作者和标签）。列表名称、成员顺序与回收站在启动、回到前台、联网或编辑后自动同步。立即同步会检查两路。自动离线偏好仅保存在本机。",
                    style = MaterialTheme.typography.bodySmall)
            }
            if (!isolated && home != null) {
                if (rows.any { it.deleted }) item {
                    SettingsRow("回收站", "服务器确认删除后保留 30 天", enabled = true) { home.open(ListPage.TRASH) }
                }
                items(rows.filter { it.problem != null }) { row ->
                    SettingsRow("核对「${row.name}」", row.syncLabel, enabled = true) {
                        home.failure = null
                        correction = row
                    }
                }
                items(rows.filter { it.conflictOf != null }) { row ->
                    val source = rows.find { it.playlistId == row.conflictOf }?.name ?: row.conflictOf!!.take(8)
                    SettingsRow(row.name, "冲突来源 · $source", enabled = true) {
                        home.open(if (row.deleted) ListPage.TRASH else ListPage.MANAGE, row)
                    }
                }
                item { Text("同步记录", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.secondary) }
                items(records) {
                    Column {
                        Text(it.reason + " · " + syncTime(it.at), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(it.summary, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        SyncButton(car, media, summary)
    }
}
