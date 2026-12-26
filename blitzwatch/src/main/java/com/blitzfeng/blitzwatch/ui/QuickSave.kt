package com.blitzfeng.blitzwatch.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal data class SaveNotice(val message: String, val film: Film, val receipt: QuickAddition? = null,
    val expires: Long = SystemClock.elapsedRealtime() + 5000)
internal data class SaveChoice(val film: Film, val rows: List<PlaylistSummary>, val before: Assignment,
    val receipt: QuickAddition?)

// 播放页持有提示，不跟随播放器或当前遍次重建。弹层和回执只引用触发时的作品。
internal class QuickSave(val store: PlaylistRepository, val viewing: ViewingStore, private val scope: CoroutineScope) {
    var notice by mutableStateOf<SaveNotice?>(null)
    var choice by mutableStateOf<SaveChoice?>(null)
    var busy by mutableStateOf(false)
    var failure by mutableStateOf<String?>(null)

    private fun run(film: Film, action: suspend () -> Unit) {
        if (busy || film.asset.localId != store.revision.localId) return
        busy = true
        notice = null
        failure = null
        scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                val message = (e as? PlaylistConflict)?.message ?: "保存失败，请重试"
                if (choice != null) failure = message else notice = SaveNotice(message, film)
            } finally {
                busy = false
            }
        }
    }

    fun open(film: Film, quick: Boolean, receipt: QuickAddition? = null) = run(film) {
        val video = film.asset.videoId
        viewing.flush()
        val result = if (quick) store.quick(video) else null
        if (result == null) {
            val rows = store.observe().first().filterNot { it.deleted }
            choice = SaveChoice(film, rows, store.assignment(video), receipt)
        } else notice = if (result.operation != null) SaveNotice("已加入「${result.name}」 · 待同步", film, result)
            else SaveNotice("已在「${result.name}」中", film)
    }

    fun act(value: SaveNotice, change: Boolean) {
        val receipt = value.receipt ?: return
        if (notice !== value || SystemClock.elapsedRealtime() >= value.expires) return
        if (change) open(value.film, false, receipt)
        else run(value.film) {
            store.change(receipt)
            notice = SaveNotice("已撤销", value.film)
        }
    }

    fun save(value: SaveChoice, selected: Set<String>, create: String?, auto: Boolean = false) = run(value.film) {
        if (value.receipt != null) store.change(value.receipt, selected.singleOrNull(), create, auto)
        else store.assign(value.before, selected, create, auto)
        choice = null
        notice = SaveNotice("已保存在本机 · 待同步", value.film)
    }
}

@Composable
internal fun QuickFeedback(state: QuickSave, modifier: Modifier) {
    val notice = state.notice ?: return
    LaunchedEffect(notice) {
        // 与手势使用同一真实时钟，避免动画帧或测试帧时钟暂停时延长反馈。
        withContext(Dispatchers.Main.immediate) {
            delay((notice.expires - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            if (state.notice === notice) state.notice = null
        }
    }
    Surface(modifier.padding(horizontal = BlitzSpacing.content).widthIn(max = 560.dp),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.heightIn(min = 56.dp).padding(horizontal = BlitzSpacing.inline),
            verticalAlignment = Alignment.CenterVertically) {
            Text(notice.message, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall)
            if (notice.receipt != null) {
                TextButton({ state.act(notice, true) }) { Text("更改") }
                TextButton({ state.act(notice, false) }) { Text("撤销") }
            }
        }
    }
}

@Composable
internal fun QuickChoice(state: QuickSave, covers: CoverLoader) {
    val value = state.choice ?: return
    val change = value.receipt
    var selected by remember(value) { mutableStateOf(value.before.relations.keys.toSet()) }
    var auto by remember(value) { mutableStateOf(false) }
    var name by remember(value) { mutableStateOf<String?>(null) }
    val close = {
        if (!state.busy) {
            if (name != null) { name = null; auto = false } else state.choice = null
            state.failure = null
        }
    }
    WatchSheet(when {
        name != null -> "新建播放列表"
        change != null -> "更改播放列表"
        else -> "加入播放列表"
    }, close) {
        LazyColumn(Modifier.weight(1f, false).fillMaxWidth()) {
            item {
                val card by videoCard(state.viewing, state.store.revision, value.film.asset.videoId)
                Row(Modifier.fillMaxWidth().padding(vertical = BlitzSpacing.inline),
                    horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
                    verticalAlignment = Alignment.CenterVertically) {
                    Thumbnail(card?.getOrNull(), state.store.revision, covers)
                    ItemLabel(value.film.title, value.film.author, Modifier.weight(1f))
                }
                state.failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            if (name != null) item {
                ListName(name.orEmpty()) { name = it }
                AutoOffline(auto) { auto = it }
            }
            else {
                if (value.rows.isEmpty()) item { Text("还没有播放列表") }
                items(value.rows, key = { it.playlistId }) { row ->
                    val id = row.playlistId
                    val checked = if (change != null) id == change.list else id in selected
                    val toggle = {
                        if (change != null) state.save(value, setOf(id), null)
                        else selected = if (checked) selected - id else selected + id
                    }
                    PlaylistRow(row, state.store.revision, covers, checked, toggle) {
                        if (change == null) Checkbox(checked, { toggle() })
                        else if (checked) Text("当前")
                    }
                }
                item { TextButton({ name = "" }) { Text("新建播放列表") } }
            }
        }
        if (change == null || name != null) {
            ListButtons(close, if (name == null) "保存" else "创建并加入", !state.busy) {
                state.save(value, selected, name, auto)
            }
        }
    }
}
