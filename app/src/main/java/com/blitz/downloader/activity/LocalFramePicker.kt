package com.blitz.downloader.activity

import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.widget.VideoView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import coil.compose.AsyncImage
import com.blitz.downloader.util.VideoFrameExtractor
import com.blitz.downloader.util.ThresholdFrameSelector
import com.blitz.downloader.util.FrameIssue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.util.Locale

internal fun frameTime(ms: Long): String =
    String.format(Locale.ROOT, "%02d:%02d.%03d", ms / 60000, ms / 1000 % 60, ms % 1000)

/** 播放用来找位置。暂停后让用户核对实际要使用的 JPEG，避免播放器跳到相邻同步帧。 */
@Composable
internal fun LocalFramePicker(
    title: String,
    confirm: String,
    initialMs: Long,
    source: suspend () -> Uri?,
    dismiss: () -> Unit,
    onChoose: (Long, ByteArray) -> Unit,
) {
    val context = LocalContext.current
    var uri by remember { mutableStateOf<Uri?>(null) }
    var duration by remember { mutableLongStateOf(0L) }
    var position by rememberSaveable { mutableLongStateOf(initialMs) }
    var preview by remember { mutableStateOf<Pair<Long, ByteArray>?>(null) }
    var warning by remember { mutableStateOf<String?>(null) }
    var playing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var playbackFailed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val reader = MediaMetadataRetriever()
            try {
                val video = requireNotNull(source())
                reader.setDataSource(context, video)
                val length = requireNotNull(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull())
                require(length in 1..Int.MAX_VALUE.toLong())
                position = position.coerceIn(0, length - 1)
                uri = video
                duration = length
                snapshotFlow { if (playing) null else position }.collectLatest { ms ->
                    error = null
                    if (ms == null || preview?.first == ms) return@collectLatest
                    delay(80)
                    val bytes = VideoFrameExtractor.frameAt(reader, ms)
                    ensureActive()
                    if (bytes == null) error = "此处无法截帧，请拖到其他位置。"
                    else {
                        warning = when (ThresholdFrameSelector.issues(bytes, emptyList()).firstOrNull()) {
                            FrameIssue.BLUR -> "这张图可能模糊，建议前后微调，也可保留手选。"
                            FrameIssue.LIGHT -> "这张图可能过暗或过亮，仍可手动选用。"
                            else -> null
                        }
                        preview = ms to bytes
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "原视频不存在、无法读取或格式不受支持。请检查文件与访问权限。"
            } finally {
                runCatching { reader.release() }
            }
        }
    }
    val last = (duration - 1).coerceAtLeast(0L)
    val chosen = preview?.takeIf { it.first == position && !playing && error == null }
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Text("拖动进度条或静音播放，暂停后可微调。确认前请核对画面，取消保留原选择。", style = MaterialTheme.typography.bodySmall)
                if (duration > 0) {
                    Box(Modifier.fillMaxWidth().height(260.dp), contentAlignment = Alignment.Center) {
                        if (playing) {
                            val player = remember { VideoView(context) }
                            val startMs = remember { position }
                            var ready by remember { mutableStateOf(false) }
                            var disposed by remember { mutableStateOf(false) }
                            DisposableEffect(player) {
                                onDispose {
                                    disposed = true
                                    player.setOnPreparedListener(null)
                                    player.setOnErrorListener(null)
                                    player.setOnCompletionListener(null)
                                    player.stopPlayback()
                                }
                            }
                            AndroidView(factory = {
                                player.apply {
                                    setOnPreparedListener { mp ->
                                        mp.setVolume(0f, 0f)
                                        // VideoView 默认向前跳到同步帧，长 GOP 视频可能退回片头。
                                        // 等待普通帧定位完成后才开始回读进度，避免瞬间的 0 覆盖选择。
                                        if (startMs == 0L) {
                                            ready = true
                                            start()
                                        } else {
                                            mp.setOnSeekCompleteListener {
                                                if (!disposed && playing && !ready) {
                                                    ready = true
                                                    start()
                                                }
                                            }
                                            if (Build.VERSION.SDK_INT >= 26) mp.seekTo(startMs, MediaPlayer.SEEK_CLOSEST)
                                            else seekTo(startMs.toInt())
                                        }
                                    }
                                    setOnCompletionListener { position = last; playing = false }
                                    setOnErrorListener { _, _, _ ->
                                        playbackFailed = true
                                        playing = false
                                        true
                                    }
                                    setVideoURI(uri)
                                }
                            })
                            LaunchedEffect(player) {
                                while (isActive) {
                                    delay(80)
                                    if (ready && player.isPlaying) position = player.currentPosition.toLong().coerceIn(0, last)
                                }
                            }
                        } else if (chosen != null) {
                            AsyncImage(chosen.second, "所选画面", Modifier.fillMaxSize())
                        } else if (error == null) CircularProgressIndicator()
                    }
                    Text("${frameTime(position)} / ${frameTime(duration)}")
                    Slider(value = position.toFloat(), onValueChange = {
                        playing = false
                        position = it.toLong().coerceIn(0, last)
                    }, valueRange = 0f..last.coerceAtLeast(1).toFloat(),
                        modifier = Modifier.semantics { contentDescription = "拖动选择视频画面" })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { position = (position - 100).coerceAtLeast(0) },
                            enabled = !playing && position > 0) { Text("退 0.1 秒") }
                        TextButton(onClick = {
                            if (!playing && position == last) position = 0
                            playing = !playing
                        }, enabled = !playbackFailed) { Text(if (playing) "暂停" else "播放") }
                        TextButton(onClick = { position = (position + 100).coerceAtMost(last) },
                            enabled = !playing && position < last) { Text("进 0.1 秒") }
                    }
                    if (playbackFailed) Text("播放失败，仍可拖动选帧。")
                } else if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (chosen != null) warning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = dismiss) { Text("取消") }
                    Button(enabled = chosen != null, onClick = {
                        chosen?.let { onChoose(it.first, it.second) }
                    }) { Text(confirm) }
                }
            }
        }
    }
}
