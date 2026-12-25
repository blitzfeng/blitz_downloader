package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import java.text.SimpleDateFormat
import java.util.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

internal class HistoryDates(now: Long, zone: TimeZone = TimeZone.getDefault()) {
    private val day = Calendar.getInstance(zone).apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    private val today = day.timeInMillis
    private val yesterday = day.apply { add(Calendar.DATE, -1) }.timeInMillis
    private val week = day.apply { add(Calendar.DATE, -5) }.timeInMillis

    fun group(ms: Long) = when {
        ms >= today -> "今天"
        ms >= yesterday -> "昨天"
        ms >= week -> "最近 7 天"
        else -> "更早"
    }
}

@Composable
internal fun HistoryScreen(
    local: LibraryState, store: ViewingStore, covers: CoverLoader, back: () -> Unit,
) = key(local.session, local.revision?.localId, local.loginRequired) {
    val revision = local.revision?.takeUnless { local.loginRequired }
    val owner = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val history by produceState<List<HistoryEntry>?>(null) {
        if (revision != null) store.history(revision.localId).catch { message = "读取历史失败" }.collect { value = it }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = BlitzSpacing.content)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(back) { Icon(painterResource(R.drawable.ic_back), "返回设置") }
            Text("播放历史", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            TextButton({ confirm = true }, enabled = revision != null && !busy) { Text("清除") }
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val records = history
        when {
            revision == null -> Text("请先连接视频库")
            records == null -> if (message == null) CircularProgressIndicator()
            records.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("暂无播放历史") }
            else -> {
                val groups = remember(records) {
                    val dates = HistoryDates(System.currentTimeMillis())
                    records.groupBy { dates.group(it.watchedMs) }
                }
                val format = remember { SimpleDateFormat("MM-dd HH:mm", Locale.ROOT) }
                LazyColumn {
                    groups.forEach { (day, entries) ->
                        item(key = day) {
                            Text(day, Modifier.padding(vertical = BlitzSpacing.cardGap),
                                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.secondary)
                        }
                        items(entries, key = { it.entryId }) { entry ->
                            val result by videoCard(store, revision, entry.videoId)
                            val card = result?.getOrNull()
                            Row(Modifier.fillMaxWidth().padding(vertical = BlitzSpacing.inline),
                                horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap),
                                verticalAlignment = Alignment.CenterVertically) {
                                Thumbnail(card, revision, covers)
                                val stamp = format.format(Date(entry.watchedMs))
                                ItemLabel(card?.description ?: if (result == null) "读取中" else "作品已失效",
                                    "$stamp · ${time(entry.positionMs)}  ${card?.author.orEmpty()}", Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
    if (confirm && revision != null) {
        var progress by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("清除播放历史？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("默认只清除本机当前库的历史，保留续播进度和已看标记。列表、文件和缓存不受影响。")
                    Row(Modifier.fillMaxWidth().heightIn(min = BlitzSpacing.touchTarget)
                        .toggleable(progress, role = Role.Checkbox) { progress = it },
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(progress, null)
                        Text("同时清除续播进度", Modifier.padding(start = BlitzSpacing.inline))
                    }
                    Text("勾选后还会清除首页、最近临时队列和本库所有列表的观看点。已看标记仍保留。",
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            dismissButton = { TextButton({ confirm = false }) { Text("取消") } },
            confirmButton = {
                TextButton({
                    confirm = false
                    busy = true
                    val result = store.clear(revision.localId, local.session, progress)
                    owner.launch {
                        val cleared = runCatching { result.await() }.getOrDefault(false)
                        message = if (cleared) null else "清除失败，请重试"
                        busy = false
                    }
                }) { Text("确认清除") }
            },
        )
    }
}
