package com.blitz.downloader.activity

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.blitz.downloader.dialog.BlitzComposeDialog
import com.blitz.downloader.dialog.DialogActions
import com.blitz.downloader.dialog.DialogHeadline
import com.blitz.downloader.util.FrameIssue
import com.blitz.downloader.util.ThresholdFrameSelector
import com.blitz.downloader.util.VideoFrameExtractor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import java.util.Locale

internal fun frameTime(ms: Long): String =
    String.format(Locale.ROOT, "%02d:%02d.%03d", ms / 60000, ms / 1000 % 60, ms % 1000)

internal data class FrameTarget(val ms: Long, val dragging: Boolean) {
    // 拖动时允许略滞后的缩略图接续显示。停止后只接受对应位置的精确截图。
    fun accepts(decoded: FrameTarget) = if (dragging) decoded.dragging else this == decoded
}

/** 播放期间目标为空。原生取帧不可中断，串行处理并跳过积压的中间位置。 */
internal suspend fun <T> Flow<FrameTarget?>.readFrames(
    current: () -> FrameTarget?,
    decode: suspend (FrameTarget) -> T,
    display: (FrameTarget, T) -> Unit,
) {
    conflate().collect { request ->
        if (request == null) return@collect
        val frame = decode(request)
        if (current()?.accepts(request) == true) display(request, frame)
    }
}

private data class Preview(
    val ms: Long, val image: Bitmap, val jpeg: ByteArray? = null, val warning: String? = null,
)

private fun MediaMetadataRetriever.preview(target: FrameTarget): Preview? {
    val ms = target.ms
    if (target.dragging) {
        val bitmap = if (Build.VERSION.SDK_INT >= 27) {
            getScaledFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST, 384, 384)
        } else getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
        return bitmap?.let { Preview(ms, it) }
    }
    val jpeg = VideoFrameExtractor.frameAt(this, ms) ?: return null
    val image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
    val warning = when (ThresholdFrameSelector.issues(ThresholdFrameSelector.measure(image), emptyList()).firstOrNull()) {
        FrameIssue.BLUR -> "这张图可能模糊，建议前后微调，也可保留手选。"
        FrameIssue.LIGHT -> "这张图可能过暗或过亮，仍可手动选用。"
        else -> null
    }
    return Preview(ms, image, jpeg, warning)
}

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
    var preview by remember { mutableStateOf<Preview?>(null) }
    var playing by remember { mutableStateOf(false) }
    var videoVisible by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var playbackFailed by remember { mutableStateOf(false) }
    val interactions = remember { MutableInteractionSource() }
    val dragging by interactions.collectIsDraggedAsState()
    fun target() = if (playing) null else FrameTarget(position, dragging)

    LaunchedEffect(Unit) {
        val reader = MediaMetadataRetriever()
        try {
            val (video, length) = withContext(Dispatchers.IO) {
                val video = requireNotNull(source())
                reader.setDataSource(context, video)
                val length = requireNotNull(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull())
                require(length in 1..Int.MAX_VALUE.toLong())
                video to length
            }
            position = position.coerceIn(0, length - 1)
            duration = length
            uri = video
            snapshotFlow { target() }.readFrames(::target, { request ->
                error = null
                withContext(Dispatchers.IO) {
                    try { reader.preview(request) } catch (_: Exception) { null }
                }
            }) { request, next ->
                if (next != null) {
                    preview = next
                    videoVisible = false
                } else if (!request.dragging) error = "此处无法截帧，请拖到其他位置。"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = "原视频不存在、无法读取或格式不受支持。请检查文件与访问权限。"
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { reader.release() } }
        }
    }

    val last = (duration - 1).coerceAtLeast(0L)
    val chosen = preview?.takeIf { it.jpeg != null && target() == FrameTarget(it.ms, false) && !videoVisible && error == null }
    BlitzComposeDialog(dismiss) {
        Column {
            DialogHeadline(title)
            Spacer(Modifier.height(16.dp))
            Column(Modifier.weight(1f, fill = false).padding(horizontal = 24.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("拖动预览，松手后核对截图。也可静音播放，暂停后微调。", style = MaterialTheme.typography.bodyMedium)
                val video = uri
                if (video != null) {
                    val player = remember(video) {
                        FramePickerPlayer(context, video,
                            onFirstFrame = { videoVisible = true },
                            onEnd = { position = last; playing = false },
                            onFailure = { playbackFailed = true; playing = false; videoVisible = false })
                    }
                    fun pause() {
                        player.position()?.let { position = it.coerceIn(0, last) }
                        player.pause()
                        playing = false
                    }
                    val lifecycle = LocalLifecycleOwner.current.lifecycle
                    DisposableEffect(player, lifecycle) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_PAUSE && playing) pause()
                        }
                        lifecycle.addObserver(observer)
                        onDispose {
                            lifecycle.removeObserver(observer)
                            player.release()
                        }
                    }
                    LaunchedEffect(playing) {
                        while (playing) {
                            delay(80)
                            if (playing) player.position()?.let { position = it.coerceIn(0, last) }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(260.dp).background(Color.Black), contentAlignment = Alignment.Center) {
                        AndroidView(factory = { player }, modifier = Modifier.fillMaxSize())
                        if (!videoVisible) {
                            val still = preview
                            if (still != null) {
                                Image(still.image.asImageBitmap(), "所选画面", Modifier.fillMaxSize().background(Color.Black))
                            } else if (error == null) CircularProgressIndicator()
                        }
                    }
                    Text("${frameTime(position)} / ${frameTime(duration)}", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = position.toFloat(), onValueChange = {
                        if (playing) pause()
                        position = it.toLong().coerceIn(0, last)
                    }, valueRange = 0f..last.coerceAtLeast(1).toFloat(), interactionSource = interactions,
                        modifier = Modifier.semantics { contentDescription = "拖动选择视频画面" })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { position = (position - 100).coerceAtLeast(0) },
                            enabled = !playing && position > 0) { Text("退 0.1 秒") }
                        TextButton(onClick = {
                            if (playing) pause() else {
                                if (position == last) position = 0
                                error = null
                                playing = true
                                player.play(position)
                            }
                        }, enabled = !playbackFailed && !dragging) { Text(if (playing) "暂停" else "播放") }
                        TextButton(onClick = { position = (position + 100).coerceAtMost(last) },
                            enabled = !playing && position < last) { Text("进 0.1 秒") }
                    }
                    if (playbackFailed) Text("播放失败，仍可拖动选帧。")
                } else if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                chosen?.warning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            Spacer(Modifier.height(24.dp))
            DialogActions {
                TextButton(onClick = dismiss) { Text("取消") }
                TextButton(enabled = chosen != null, onClick = {
                    chosen?.jpeg?.let { onChoose(chosen.ms, it) }
                }) { Text(confirm) }
            }
        }
    }
}
