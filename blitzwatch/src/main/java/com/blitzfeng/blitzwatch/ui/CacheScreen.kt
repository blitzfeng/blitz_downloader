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
private fun Usage(space: Space, covers: Long?, car: Boolean, offline: OfflineUsage?, limit: Long, promised: Long) {
    val video = space.used
    val total = if (video != null && covers != null && offline != null) video + covers + offline.complete + offline.partial else null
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
                    Text("离线视频  ${capacity(offline?.complete)}")
                    Text("未完成下载  ${capacity(offline?.partial)}")
                    Text("播放缓存  ${capacity(video)}", color = colors.primary)
                    Text("封面缓存  ${capacity(covers)}", color = colors.tertiary)
                }
            }
            HorizontalDivider()
            Text("设备剩余空间  ${capacity(space.available)}")
            Text("系统预留 ${reserve(car) / GB} GB · 封面上限 256 MB\n离线上限 ${limit / GB} GB",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            Text("所有库合计 · 在途待写 ${capacity(promised)}（未计入占用）", style = MaterialTheme.typography.bodySmall)
            if (offline != null && offline.complete + offline.partial + promised >= limit) {
                Text("离线配额已满，请清理或调高上限", color = colors.error)
            }
            Text("待释放 ${capacity(offline?.let { space.pending + it.pending })}（已计入占用）")
        }
    }
}

internal data class StorageSnapshot(
    val revision: Long, val space: Space, val cover: Long?, val usage: OfflineUsage?,
)

// 设备级设置由 WatchViewModel 持有。离开路由不解除写入占用，也不丢弃迟到结果。
internal class StorageActions(private val owner: CoroutineScope) {
    var busy by mutableStateOf(false)
        private set
    var quotaResult by mutableStateOf<String?>(null)
        private set
    var limitResult by mutableStateOf<String?>(null)
        private set
    private var pending: Job? = null
    var revision by mutableLongStateOf(0L)
        private set

    // 即使一次保存快到界面从未看到 busy=true，旧快照也不能重新启用操作。
    fun invalidate() { revision++ }

    fun ready(snapshot: StorageSnapshot?) = !busy && snapshot?.revision == revision

    suspend fun awaitIdle() { pending?.join() }

    private fun submit(report: (String) -> Unit, operation: suspend () -> String) {
        if (busy) return
        busy = true
        report("正在保存…")
        pending = owner.launch {
            try {
                report(withContext(Dispatchers.IO + NonCancellable) { operation() })
            } finally {
                invalidate()
                busy = false
            }
        }
    }

    fun quota(bytes: Long, persist: suspend (Long) -> Unit) = submit({ quotaResult = it }) {
        runCatching { persist(bytes); "配额已保存" }.getOrDefault("离线视频配额未保存，请重新选择。")
    }

    fun limit(limit: CacheLimit, persist: suspend (CacheLimit) -> Unit, cache: PlaybackCache) =
        submit({ limitResult = it }) {
            try {
                persist(limit)
            } catch (_: Exception) {
                return@submit "播放缓存上限未保存，请重新选择。"
            }
            runCatching { cache.adjust(limit.bytes).summary() }
                .getOrDefault("上限已保存，缓存清理失败，请重试清理。")
        }
}

@Composable
internal fun CacheScreen(
    cache: PlaybackCache, covers: CoverLoader, car: Boolean, enabled: Boolean,
    actions: StorageActions, persist: suspend (CacheLimit) -> Unit, persistQuota: suspend (Long) -> Unit,
    backLabel: String, back: () -> Unit,
) {
    val owner = rememberCoroutineScope()
    var action by remember { mutableStateOf<Action?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf(false) }
    val repo = LocalRepository.current
    val revision = actions.revision
    var snapshot by remember(cache, repo) { mutableStateOf<StorageSnapshot?>(null) }
    val busy = clearing || !actions.ready(snapshot)
    // 单一读取协程按代次发布完整快照，提交结束后立即换代，旧读取不可回写。
    LaunchedEffect(cache, repo, revision) {
        while (true) {
            val next = withContext(Dispatchers.IO) {
                StorageSnapshot(revision, cache.space(), runCatching { covers.diskBytes() }.getOrNull(),
                    runCatching { repo?.usage() }.getOrNull())
            }
            if (revision != actions.revision) return@LaunchedEffect
            snapshot = next
            delay(1000)
        }
    }
    fun execute(change: Action) {
        action = null
        if (change.limit != null) {
            actions.limit(change.limit, persist, cache)
            return
        }
        clearing = true
        owner.launch {
            result = withContext(NonCancellable + Dispatchers.IO) {
                runCatching {
                    if (change.covers) "已释放 ${capacity(covers.clear())} · 封面缓存"
                    else cache.adjust(clear = true).summary()
                }.getOrDefault("操作失败，请重试")
            }
            actions.invalidate()
            clearing = false
        }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = if (car) 960.dp else 560.dp).fillMaxWidth()
            .padding(horizontal = BlitzSpacing.content)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(back) { Icon(painterResource(R.drawable.ic_back), backLabel) }
                Text("空间管理", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            val shown = snapshot ?: return@Column
            val current = shown.space
            val cover = shown.cover
            val video = ((current.used ?: 0) - current.pending).coerceAtLeast(0)
            val images = cover ?: 0L
            Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = BlitzSpacing.content),
                verticalArrangement = Arrangement.spacedBy(BlitzSpacing.content)) {
                if (!enabled) Text("设置读取失败，请返回设置重新读取。", color = MaterialTheme.colorScheme.error)
                Usage(current, cover, car, shown.usage, cache.offlineLimit(), cache.promised())
                Surface(shape = MaterialTheme.shapes.medium) {
                    Column {
                        SettingsRow("离线视频配额", "${cache.offlineLimit() / GB} GB · 调低不会删除已有文件",
                            enabled = enabled && !busy) { editing = true }
                        if (shown.revision == revision) actions.quotaResult?.let { Text(it, Modifier.padding(horizontal = BlitzSpacing.content)) }
                        val label = CacheLimit.entries.firstOrNull { it.bytes == cache.limit }?.label
                        SettingsRow("播放缓存上限", "${label ?: capacity(cache.limit)} · 超限时清理最久未用的片段",
                            enabled = enabled && !busy) { choosing = true }
                        if (shown.revision == revision) actions.limitResult?.let { Text(it, Modifier.padding(horizontal = BlitzSpacing.content)) }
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
            if (editing && enabled) {
                var input by remember { mutableStateOf((cache.offlineLimit() / GB).toString()) }
                val bytes = parseQuota(input)
                AlertDialog(onDismissRequest = { editing = false }, title = { Text("调整离线视频配额") },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            OutlinedTextField(input, { input = it }, label = { Text("正整数（GB）") },
                                singleLine = true, isError = bytes == null,
                                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
                            Text("所有库共用。调低后空间不足的任务将暂停，保留已有文件和断点。")
                        }
                    },
                    dismissButton = { TextButton({ editing = false }) { Text("取消") } },
                    confirmButton = { TextButton({
                        editing = false
                        actions.quota(requireNotNull(bytes), persistQuota)
                    }, enabled = bytes != null) { Text("保存") } })
            }
            if (choosing && enabled) WatchSheet("播放缓存上限", { choosing = false }) {
                Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                    for (limit in CacheLimit.entries) {
                        SettingsRow(limit.label, "", selected = limit.bytes == cache.limit) {
                            choosing = false
                            val change = Action(if (limit == CacheLimit.OFF) "关闭播放缓存" else "调整为${limit.label}",
                                (video - limit.bytes).coerceAtLeast(0), limit)
                            if (limit.bytes < cache.limit) action = change
                            else if (limit.bytes > cache.limit) execute(change)
                        }
                    }
                }
            }
            action?.takeIf { enabled || it.limit == null }?.let { change -> Confirm(change, { action = null }) { execute(change) } }
        }
    }
}
