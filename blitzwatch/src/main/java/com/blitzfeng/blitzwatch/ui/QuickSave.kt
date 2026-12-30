package com.blitzfeng.blitzwatch.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.data.connection.localPlaylists
import com.blitzfeng.blitzwatch.data.connection.shortLibraryId
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal data class SaveNotice(val message: String, val film: Film, val receipt: QuickAddition? = null,
    val canChange: Boolean = receipt != null, val expires: Long = SystemClock.elapsedRealtime() + 5000)
internal data class SaveChoice(val film: Film, val rows: List<PlaylistSummary>, val before: Assignment,
    val single: Boolean, val receipt: QuickAddition?)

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

    fun open(film: Film, quick: Boolean) = run(film) {
        viewing.flush()
        if (!quick) return@run choose(film, single = false)
        val result = store.quick(film.asset.videoId)
        notice = when {
            result == null -> SaveNotice("尚未加入，请选择播放列表", film, canChange = true)
            result.operation == null -> SaveNotice("已在「${result.name}」中", film, result)
            else -> SaveNotice("已加入「${result.name}」" + if (store.revision.scope.localPlaylists) "" else " · 待同步", film, result)
        }
    }

    private suspend fun choose(film: Film, single: Boolean, receipt: QuickAddition? = null) {
        val rows = store.observe().first().filterNot { it.deleted }
        choice = SaveChoice(film, rows, store.assignment(film.asset.videoId), single, receipt)
    }

    fun act(value: SaveNotice, change: Boolean) {
        if (notice !== value || SystemClock.elapsedRealtime() >= value.expires) return
        if (change && value.canChange) run(value.film) {
            choose(value.film, single = true, receipt = value.receipt)
        } else if (!change && value.receipt?.operation != null) run(value.film) {
            store.change(value.receipt)
            notice = SaveNotice("已撤销", value.film)
        }
    }

    fun save(value: SaveChoice, selected: Set<String>, create: String?, auto: Boolean = false) = run(value.film) {
        if (value.receipt != null) store.change(value.receipt, selected.singleOrNull(), create, auto)
        else {
            // 无默认目标时只追加用户选择，不取消其他归属。
            val targets = if (value.single) value.before.relations.keys + selected else selected
            store.assign(value.before, targets, create, auto)
        }
        choice = null
        notice = SaveNotice(if (store.revision.scope.localPlaylists) "已保存在本机" else "已保存在本机 · 待同步", value.film)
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
        BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = BlitzSpacing.inline)) {
            @Composable fun message(modifier: Modifier) {
                Text(notice.message, modifier, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleLarge)
            }
            @Composable fun action(change: Boolean) {
                if (if (change) notice.canChange else notice.receipt?.operation != null) {
                    TextButton({ state.act(notice, change) }, Modifier.heightIn(min = 56.dp)) {
                        Text(if (change) "更改" else "撤销", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
            if (notice.canChange && maxWidth < 400.dp * LocalDensity.current.fontScale) {
                Column(Modifier.fillMaxWidth().padding(top = BlitzSpacing.inline)) {
                    message(Modifier.padding(horizontal = BlitzSpacing.inline))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        action(true)
                        action(false)
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                    action(true)
                    message(Modifier.weight(1f).padding(horizontal = BlitzSpacing.inline))
                    action(false)
                }
            }
        }
    }
}

@Composable
internal fun QuickChoice(state: QuickSave, covers: CoverLoader) {
    val value = state.choice ?: return
    var selected by remember(value) { mutableStateOf(if (value.single) emptySet() else value.before.relations.keys.toSet()) }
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
        value.single -> "更改播放列表"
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
                if (state.store.revision.scope.shortLibraryId == null) AutoOffline(auto) { auto = it }
            }
            else {
                if (value.rows.isEmpty()) item { Text("还没有播放列表") }
                items(value.rows, key = { it.playlistId }) { row ->
                    val id = row.playlistId
                    val checked = if (value.single) id == value.receipt?.list else id in selected
                    val toggle = {
                        if (value.single) state.save(value, setOf(id), null)
                        else selected = if (checked) selected - id else selected + id
                    }
                    PlaylistRow(row, state.store.revision, covers, checked, toggle) {
                        if (!value.single) Checkbox(checked, { toggle() })
                        else if (checked) Text("当前")
                    }
                }
                item { TextButton({ name = "" }) { Text("新建播放列表") } }
            }
        }
        if (!value.single || name != null) {
            ListButtons(close, if (name == null) "保存" else "创建并加入", !state.busy) {
                state.save(value, selected, name, auto)
            }
        }
    }
}
