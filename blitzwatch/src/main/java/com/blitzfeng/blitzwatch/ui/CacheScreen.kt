package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.library.CoverLoader
import com.blitzfeng.blitzwatch.playback.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsRow
import kotlinx.coroutines.*
import java.util.Locale

internal fun capacity(bytes: Long?) = when {
    bytes == null -> "未知"
    bytes < 1024 -> "$bytes B"
    bytes < MB -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    bytes < GB -> String.format(Locale.ROOT, "%.2f MB", bytes.toDouble() / MB)
    else -> String.format(Locale.ROOT, "%.2f GB", bytes.toDouble() / GB)
}

private data class Action(val title: String, val bytes: Long, val limit: CacheLimit? = null, val covers: Boolean = false)

@Composable
private fun Confirm(action: Action, cancel: () -> Unit, apply: () -> Unit) {
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(action.title + "？") },
        text = {
            Text("预计释放 ${capacity(action.bytes)}。" +
                if (action.covers) "再次浏览时加载封面会消耗流量，播放缓存和观看点保留。"
                else "正在播放的内容会在释放占用后清理。可能影响断网续播，再次播放可能消耗流量。保留离线文件和观看点。",
                Modifier.verticalScroll(rememberScrollState()))
        },
        dismissButton = { TextButton(cancel) { Text("取消") } },
        confirmButton = { TextButton(apply) {
            Text(if (action.limit == null) "确认清理" else "确认调整", color = MaterialTheme.colorScheme.error)
        } },
    )
}

private fun Reclaimed.summary() = "已释放 ${capacity(released)} · 待释放 ${capacity(pending)}"

@Composable
internal fun ClearDuringPlayback(cache: PlaybackCache, close: () -> Unit) {
    val owner = rememberCoroutineScope()
    var result by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val space by produceState<Space?>(null, cache) {
        value = withContext(Dispatchers.IO) { cache.space() }
    }
    val current = space ?: return
    val bytes = current.used
    val message = result ?: when {
        bytes == null -> "暂时无法读取缓存"
        bytes <= current.pending -> "无可清理缓存 · 待释放 ${capacity(current.pending)}"
        else -> null
    }
    if (message != null) {
        AlertDialog(onDismissRequest = close, title = { Text("播放缓存") }, text = { Text(message) },
            confirmButton = { TextButton(close) { Text("知道了") } })
    } else if (!busy) Confirm(Action("清理播放缓存", requireNotNull(bytes) - current.pending), close) {
        busy = true
        owner.launch {
            result = withContext(NonCancellable + Dispatchers.IO) {
                runCatching { cache.adjust(clear = true).summary() }.getOrDefault("清理失败，请重试")
            }
            busy = false
        }
    }
}

@Composable
private fun Usage(space: Space, covers: Long?, car: Boolean) {
    val offline = LocalOffline.current
    val video = space.used
    val total = if (video != null && covers != null) video + covers + offline.completeBytes + offline.partialBytes + offline.pendingBytes else null
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(BlitzSpacing.content),
            verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.content)) {
                val compact = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.25f
                if (!compact) Canvas(Modifier.size(64.dp)) {
                    val stroke = Stroke(8.dp.toPx())
                    drawCircle(colors.surfaceVariant, style = stroke)
                    if (total != null && total > 0) drawArc(colors.tertiary, -90f,
                        360f * ((video ?: 0L) + (covers ?: 0L)) / total, false, style = stroke)
                    if (total != null && total > 0) drawArc(colors.primary, -90f,
                        360f * (video ?: 0L) / total, false, style = stroke)
                }
                Column {
                    Text("本机占用 · ${capacity(total)}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("离线视频  ${capacity(offline.completeBytes)}")
                    Text("未完成下载  ${capacity(offline.partialBytes)}")
                    Text("播放缓存  ${capacity(video)}", color = colors.primary)
                    Text("封面缓存  ${capacity(covers)}", color = colors.tertiary)
                }
            }
            HorizontalDivider()
            Text("设备剩余空间  ${capacity(space.available)}")
            Text("系统预留 ${reserve(car) / GB} GB · 封面上限 256 MB\n离线上限 ${quota(car) / GB} GB",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (space.pending + offline.pendingBytes > 0) Text("待释放 ${capacity(space.pending + offline.pendingBytes)}")
        }
    }
}

@Composable
internal fun CacheScreen(
    cache: PlaybackCache, covers: CoverLoader, car: Boolean, enabled: Boolean,
    persist: suspend (CacheLimit) -> Unit, back: () -> Unit,
) {
    val owner = rememberCoroutineScope()
    var action by remember { mutableStateOf<Action?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var space by remember { mutableStateOf<Space?>(null) }
    var cover by remember { mutableStateOf<Long?>(null) }
    suspend fun refresh() {
        val (usage, images) = withContext(Dispatchers.IO) { cache.space() to runCatching { covers.diskBytes() }.getOrNull() }
        space = usage
        cover = images
    }
    LaunchedEffect(cache) {
        while (true) {
            refresh()
            delay(1000)
        }
    }
    fun execute(change: Action) {
        action = null
        busy = true
        owner.launch {
            result = withContext(NonCancellable + Dispatchers.IO) {
                runCatching {
                    when {
                        change.covers -> "已释放 ${capacity(covers.clear())} · 封面缓存"
                        change.limit != null -> {
                            persist(change.limit)
                            cache.adjust(change.limit.bytes).summary()
                        }
                        else -> cache.adjust(clear = true).summary()
                    }
                }.getOrDefault("操作失败，请重试")
            }
            refresh()
            busy = false
        }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = if (car) 960.dp else 560.dp).fillMaxWidth()
            .padding(horizontal = BlitzSpacing.content)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(back) { Icon(painterResource(R.drawable.ic_back), "返回设置") }
                Text("空间管理", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            val current = space ?: return@Column
            val video = ((current.used ?: 0) - current.pending).coerceAtLeast(0)
            val images = cover ?: 0L
            Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = BlitzSpacing.content),
                verticalArrangement = Arrangement.spacedBy(BlitzSpacing.content)) {
                Usage(current, cover, car)
                Surface(shape = MaterialTheme.shapes.medium) {
                    Column {
                        val label = CacheLimit.entries.firstOrNull { it.bytes == current.limit }?.label
                        SettingsRow("播放缓存上限", "${label ?: capacity(current.limit)} · 超限时清理最久未用的片段",
                            enabled = enabled && !busy) { choosing = true }
                        SettingsRow("清理播放缓存", capacity(current.used), enabled = video > 0 && !busy) {
                            action = Action("清理播放缓存", video)
                        }
                        SettingsRow("清理封面缓存", capacity(cover), enabled = images > 0 && !busy) {
                            action = Action("清理封面缓存", images, covers = true)
                        }
                    }
                }
                result?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (choosing) WatchSheet("播放缓存上限", { choosing = false }) {
                Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                    for (limit in CacheLimit.entries) {
                        SettingsRow(limit.label, "", selected = limit.bytes == current.limit) {
                            choosing = false
                            val change = Action(if (limit == CacheLimit.OFF) "关闭播放缓存" else "调整为${limit.label}",
                                (video - limit.bytes).coerceAtLeast(0), limit)
                            if (limit.bytes < current.limit) action = change
                            else if (limit.bytes > current.limit) execute(change)
                        }
                    }
                }
            }
            action?.let { change -> Confirm(change, { action = null }) { execute(change) } }
        }
    }
}
