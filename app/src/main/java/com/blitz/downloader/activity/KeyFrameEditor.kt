package com.blitz.downloader.activity

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import coil.compose.AsyncImage
import com.blitz.downloader.util.FramePick
import com.blitz.downloader.util.FramePickStore
import com.blitz.downloader.util.VideoFrameExtractor
import kotlinx.coroutines.*

private data class Draft(val point: FramePick, val bytes: ByteArray)

/** 草稿跟随弹窗，关闭即释放。只在确认时写时间点，不改历史快照。 */
@Composable
internal fun KeyFrameEditor(
    videoId: String, source: suspend () -> Uri?, originalTimes: List<Long>, replace: Long?, dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val store = remember(videoId) { FramePickStore(context.applicationContext, videoId) }
    var frames by remember { mutableStateOf(emptyList<Draft>()) }
    var revision by remember { mutableStateOf<String?>(null) }
    var edit by remember { mutableStateOf<Int?>(null) }
    var round by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(round) {
        loading = true
        note = ""
        try {
            val (version, existing, draft) = withContext(Dispatchers.IO) {
                val uri = requireNotNull(source()) { "找不到原视频，请检查下载记录。" }
                val version = requireNotNull(store.revision(uri)) { "无法读取原视频或文件版本，请检查文件权限。" }
                val existing = store.load(uri)
                val picks = when {
                    round != 0 -> emptyList()
                    replace != null -> originalTimes.map { FramePick(it, false) }
                    else -> existing
                }
                val active = coroutineContext
                val result = VideoFrameExtractor.extractForAnalysis(context, uri, false, null, picks,
                    alternate = round % 2 == 1) { active.ensureActive() }
                check(store.revision(uri) == version) { "视频有变化，请关闭后重新打开。" }
                val draft = result.frames.map { image ->
                    val ms = requireNotNull(image.estimatedMs)
                    Draft(picks.firstOrNull { it.ms == ms } ?: FramePick(ms, image.hasFace), image.jpegBytes)
                }
                Triple(version, existing, draft)
            }
            revision = version
            saved = existing.isNotEmpty()
            frames = draft
            if (round == 0 && replace != null) {
                edit = draft.indexOfFirst { it.point.ms == replace }.takeIf { it >= 0 }
            }
            note = when {
                draft.isEmpty() -> "未找到清晰画面，可手动选取或重新选帧。"
                replace != null && round == 0 -> "按当次估算时间取图，请核对整组画面。保存后覆盖已有设置。"
                saved && round == 0 -> "已载入本机保存的时间点。"
                else -> "本机选出 ${draft.size} 张。重新选帧会切换采样时间并重置草稿。"
            }
            list.scrollToItem(0)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { note = e.message ?: "读取失败，请重试。" }
        finally { loading = false }
    }
    fun finish(reset: Boolean) {
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (reset) store.reset()
                    else store.save(requireNotNull(source()) { "找不到原视频" },
                        requireNotNull(revision), frames.map { it.point })
                }
                Toast.makeText(context, if (reset) "已恢复自动选帧" else "已保存，下一次新分析生效",
                    Toast.LENGTH_SHORT).show()
                dismiss()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { note = e.message ?: "保存失败" }
            finally { saving = false }
        }
    }
    Dialog(onDismissRequest = { if (!saving) dismiss() }) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(0.9f).padding(16.dp)) {
                Text("下次分析的关键帧", style = MaterialTheme.typography.titleLarge)
                Text("只在本机预览，不调用 AI。仅保存时间点设置，不改变当次图片和独立复查。",
                    style = MaterialTheme.typography.bodySmall)
                if (loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
                    Text("正在从原视频选帧…")
                }
                if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodyMedium)
                val ready = !loading && !saving
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = ready, onClick = { loading = true; round++ }) { Text("重新选帧") }
                    if (saved) TextButton(enabled = ready, onClick = { finish(true) }) { Text("恢复自动选帧") }
                }
                LazyColumn(Modifier.weight(1f), state = list) {
                    item {
                        Text("每次最多 8 张，有门槛图时最多 6 张。超出时优先保留手选图，再按列表顺序取用。相同图片只发一次。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    items(frames.size) { index ->
                        val item = frames[index]
                        val label = "图${index+1} · ${frameTime(item.point.ms)}" + if (item.point.manual) " · 手选" else ""
                        AsyncImage(item.bytes, label, Modifier.fillMaxWidth().height(200.dp))
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(enabled = ready, onClick = { edit = index }) { Text("手动替换") }
                        }
                    }
                    if (frames.size < 8 && revision != null) item {
                        OutlinedButton(enabled = ready, onClick = { edit = frames.size }) { Text("手动添加关键帧") }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = !saving, onClick = dismiss) { Text("取消") }
                    Button(enabled = ready && frames.isNotEmpty(), onClick = { finish(false) }) { Text("保存给新分析") }
                }
            }
        }
    }
    edit?.let { index ->
        LocalFramePicker("选择关键帧", "使用这张图", frames.getOrNull(index)?.point?.ms ?: 0,
            source, { edit = null }) { ms, bytes ->
            if (frames.indices.any { it != index && (frames[it].point.ms == ms || frames[it].bytes.contentEquals(bytes)) }) {
                note = "已有相同画面，请换一个时间点。"
            } else {
                val replacement = Draft(FramePick(ms, face = false, manual = true), bytes)
                frames = frames.toMutableList().apply {
                    if (index == size) add(replacement) else set(index, replacement)
                }
                note = "已调整图${index+1}，请核对后保存。"
                scope.launch { list.scrollToItem(index + 1) }
            }
            edit = null
        }
    }
}
