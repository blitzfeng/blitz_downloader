package com.blitzfeng.blitzwatch.ui

import android.os.SystemClock
import android.view.TextureView
import android.media.session.MediaController
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.*
import androidx.compose.ui.platform.LocalDensity
import com.blitzfeng.blitzwatch.playback.videoScale
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.PlayCount
import com.blitzfeng.blitzwatch.data.connection.homeSource
import com.blitzfeng.blitzwatch.data.connection.shortLibraryId
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.playback.PlaybackError
import com.blitzfeng.blitzwatch.playback.PlaybackSession
import com.blitzfeng.core.designsystem.BlitzSpacing
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

private val topShade = Brush.verticalGradient(listOf(Color.Black.copy(alpha = .8f), Color.Transparent))
private val bottomShade = Brush.verticalGradient(
    0f to Color.Transparent, .35f to Color.Black.copy(alpha = .72f), 1f to Color.Black.copy(alpha = .96f),
)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun PlaybackScreen(
    session: PlaybackSession, car: Boolean, state: WatchState,
    onCount: (PlayCount) -> Unit, back: () -> Unit,
    store: ViewingStore, covers: CoverLoader, revision: HomeRevision?,
    shuffle: (Boolean) -> Unit, loop: (Boolean) -> Unit, lists: PlaylistRepository?, login: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val input = remember(session) { PlaybackInput(scope) }
    val binding = remember(lists) { lists?.binding() }?.collectAsState(initial = null)?.value ?: ListBinding()
    val adding = key(lists, binding) {
        val saveScope = rememberCoroutineScope()
        remember { lists?.takeUnless { binding.isolated }?.let { QuickSave(it, store, saveScope) } }
    }
    SideEffect { input.save = { quick -> session.film?.let { adding?.open(it, quick) } } }
    val activity = checkNotNull(LocalActivity.current)
    val media = session.mediaSession
    DisposableEffect(activity, media) {
        val previous = activity.mediaController
        if (media != null) activity.mediaController = MediaController(activity, media.platformToken)
        onDispose { activity.mediaController = previous }
    }
    LaunchedEffect(state.settings?.steeringEnabled, state.readFailed) { session.updateMedia() }
    SideEffect { session.car = car }
    LaunchedEffect(state.settings?.shuffle, state.settings?.loop, state.settings?.playCount) { session.modes() }
    LifecycleResumeEffect(session) {
        session.enter()
        onPauseOrDispose {
            input.interact()
            session.leave()
        }
    }
    var editing by rememberSaveable { mutableStateOf(false) }
    var panel by remember { mutableStateOf<PlayerPanel?>(null) }
    var fill by rememberSaveable { mutableStateOf(false) }
    val preview = input.preview?.takeIf { session.accepts(it.token) }
    val pinned = editing || panel != null || adding?.choice != null || adding?.notice != null ||
        !session.accepts(session.input) || !session.wantsPlay || session.ended ||
        session.error != null || state.playbackError != null || state.settings?.autoHide == false ||
        session.interrupted
    LaunchedEffect(pinned, input.touching, input.activity, session.interaction) {
        if (pinned) input.hidden = false
        if (!pinned && !input.touching && !input.hidden) {
            // 自然换遍和换片时保留累计播放时间，缓冲期间不计时。
            withContext(Dispatchers.Main.immediate) {
                var remaining = 5000L
                snapshotFlow { session.playing }.collectLatest { running ->
                    if (running && !input.hidden) {
                        val start = SystemClock.uptimeMillis()
                        try {
                            delay(remaining)
                            if (session.playing && !input.touching) input.hidden = true
                        } finally {
                            remaining -= SystemClock.uptimeMillis() - start
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(session.playing, session.player) {
        while (session.playing) {
            session.snapshot()
            delay(200)
        }
        session.snapshot()
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).testTag("playback")
        .observePlayback(input).clipToBounds(), contentAlignment = Alignment.Center) {
        val scale = videoScale(session.aspect, maxWidth / maxHeight, fill)
        // 同一作品重试时保留原画面。切片和退出销毁旧纹理，避免串帧。
        val asset = session.film?.asset
        if (asset != null) key(asset) {
            AndroidView(
                factory = { TextureView(it) },
                modifier = Modifier.aspectRatio(session.aspect).graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }.testTag("playback-video"),
                onRelease = {
                    it.keepScreenOn = false
                    if (it.tag === session.player) session.player?.clearVideoTextureView(it)
                    it.tag = null
                },
                update = { view ->
                    val player = session.player
                    if (view.tag !== player) {
                        player?.setVideoTextureView(view)
                        view.tag = player
                    }
                    view.keepScreenOn = session.playing
                },
            )
        }
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            Box(Modifier.fillMaxSize().testTag("playback-canvas")
                .playbackGestures(input, session, absolute = false)
                .semantics {
                    onClick(if (input.hidden) "显示播放控件" else "切换播放状态") {
                        input.tap(session)
                        true
                    }
                })
            if (!input.hidden || pinned) Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().background(topShade).padding(BlitzSpacing.inline),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(back, modifier = Modifier.size(BlitzSpacing.touchTarget)) {
                        Icon(painterResource(R.drawable.ic_back), "返回首页", tint = Color.White)
                    }
                    Text(stringResource(R.string.app_name), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (session.film?.asset?.videoId in LocalOffline.current.files) {
                        Text("已离线", color = Color.White, style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton({
                        fill = !fill
                        input.interact()
                    }, Modifier.heightIn(min = BlitzSpacing.touchTarget).semantics {
                        stateDescription = if (fill) "当前填充，切换到完整" else "当前完整，切换到填充"
                    }) {
                        Text(if (fill) "填充" else "完整", color = Color.White)
                    }
                    Box {
                        IconButton({ panel = PlayerPanel.MORE }, enabled = session.film != null) {
                            Icon(painterResource(R.drawable.ic_more), "更多操作", tint = Color.White)
                        }
                        DropdownMenu(panel == PlayerPanel.MORE, { panel = null }) {
                            DropdownMenuItem({ Text("视频详情") }, { panel = PlayerPanel.DETAILS })
                            if (lists != null) DropdownMenuItem({ Text("加入播放列表") }, { panel = null; input.save(true) })
                            DropdownMenuItem({ Text("清理播放缓存") }, { panel = PlayerPanel.CLEAR })
                        }
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (preview == null) Feedback(session, state.playbackError, revision?.scope?.let { it.homeSource != null || it.shortLibraryId != null } == true, login)
                    if (adding != null) QuickFeedback(adding, Modifier.align(Alignment.BottomCenter))
                }
                Column(Modifier.fillMaxWidth().background(bottomShade).padding(BlitzSpacing.content)
                    .padding(top = BlitzSpacing.section), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
                        IconButton({ editing = true }, enabled = !state.readFailed,
                            modifier = Modifier.size(BlitzSpacing.touchTarget)
                                .border(1.dp, Color.White.copy(alpha = .5f), CircleShape)) {
                            Icon(painterResource(R.drawable.ic_repeat), "每条播放次数，${state.settings?.playCount?.label}",
                                tint = Color.White)
                        }
                        session.film?.let { film ->
                            Column(Modifier.weight(1f)) {
                                val type = MaterialTheme.typography
                                Text(film.title.ifBlank { "暂无描述" }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = type.bodyMedium, fontWeight = FontWeight.Bold)
                                Text(buildAnnotatedString {
                                    append("@${film.author.ifBlank { "未知作者" }}")
                                    withStyle(type.bodyMedium.toSpanStyle()) {
                                        film.tags.forEach { append("  #$it") }
                                    }
                                }, style = if (car) type.headlineSmall else type.titleLarge,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Progress(session, input, preview)
                    Controls(session, car) { panel = it }
                }
            }
            if (preview != null) SeekPreview(preview)
            else if (session.error == null) session.notice?.let { text ->
                Box(Modifier.align(Alignment.TopCenter).padding(top = BlitzSpacing.touchTarget + BlitzSpacing.content)) {
                    PlaybackMessage { Text(text, Modifier.padding(BlitzSpacing.content)) }
                }
            }
        }
    }
    if (adding != null) QuickChoice(adding, covers)
    if (editing) PlayCountSheet(state.settings?.playCount ?: PlayCount(), onCount) { editing = false }
    val close = { panel = null }
    when (panel) {
        PlayerPanel.QUEUE -> {
            val round = session.round
            val turn = session.turn
            if (round != null && turn != null && revision != null) {
                QueuePanel(revision, store, covers, round, turn.index, close, session::jump, if (lists == null) null else ({
                    close()
                    input.save(true)
                }))
            }
        }
        PlayerPanel.ORDER -> WatchSheet("播放顺序", close) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                state.settings?.let { OrderSwitches(it, !state.readFailed, shuffle, loop, state) }
            }
        }
        PlayerPanel.DETAILS -> session.film?.let { Details(it, session.resolution, session.cache, revision, close) }
        PlayerPanel.CLEAR -> ClearDuringPlayback(session.cache, close)
        else -> Unit
    }
}

private enum class PlayerPanel { ORDER, QUEUE, MORE, DETAILS, CLEAR }

@Composable
private fun Feedback(session: PlaybackSession, writeError: String?, home: Boolean, login: () -> Unit) {
    val problem = session.error
    val message = when {
        problem != null -> problem.message
        session.saveFailed -> "观看进度未保存"
        writeError != null -> writeError
        session.ended -> "已播放完毕"
        session.buffering && session.frame -> "缓冲中"
        session.buffering || !session.frame -> "正在准备视频"
        !session.playing -> "已暂停"
        else -> return
    }
    PlaybackMessage {
        val scroll = if (problem != null) Modifier.verticalScroll(rememberScrollState()) else Modifier
        Column(scroll.padding(BlitzSpacing.content),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(message, style = MaterialTheme.typography.bodyLarge)
            if (problem != null && problem != PlaybackError.CHANGED) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                    if (problem == PlaybackError.LOGIN) Button(login) { Text("重新登录") }
                    Button(session::retry) { Text("重试") }
                    if (problem == PlaybackError.OFFLINE && !home) {
                        Button(session::playOffline, enabled = session.offlineIds.isNotEmpty()) { Text("播放已离线视频") }
                    } else if (session.next) TextButton({ session.move(true) }) { Text("跳过", color = Color.White) }
                }
                if (problem == PlaybackError.OFFLINE && !home && session.offlineIds.isEmpty()) {
                    Text(if (session.checkingCopies) "正在检查离线视频" else "本库暂无已离线视频",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun Controls(session: PlaybackSession, car: Boolean, show: (PlayerPanel) -> Unit) {
    val colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White,
        disabledContentColor = Color.White.copy(alpha = .38f))
    val active = session.turn != null && session.error == null
    val order = @Composable {
        IconButton({ show(PlayerPanel.ORDER) }, Modifier.size(BlitzSpacing.touchTarget), colors = colors) {
            Icon(painterResource(R.drawable.ic_sort), "播放顺序")
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (car) Arrangement.spacedBy(6.dp) else Arrangement.SpaceBetween) {
        if (!car) order()
        IconButton({ session.move(false) }, Modifier.size(BlitzSpacing.touchTarget), enabled = session.previous, colors = colors) {
            Icon(painterResource(R.drawable.ic_previous), "上一条", Modifier.size(36.dp))
        }
        FilledIconButton(session::toggle, modifier = Modifier.size(if (car) 64.dp else 58.dp), enabled = active,
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.White, contentColor = Color.Black)) {
            val pause = session.wantsPlay && active
            Icon(painterResource(if (pause) R.drawable.ic_pause else R.drawable.ic_play),
                if (session.ended) "重新播放" else if (pause) "暂停" else "播放", Modifier.size(32.dp))
        }
        IconButton({ session.move(true) }, Modifier.size(BlitzSpacing.touchTarget), enabled = session.next, colors = colors) {
            Icon(painterResource(R.drawable.ic_next), "下一条", Modifier.size(36.dp))
        }
        if (car) {
            Spacer(Modifier.weight(1f))
            order()
        }
        IconButton({ show(PlayerPanel.QUEUE) }, Modifier.size(BlitzSpacing.touchTarget),
            enabled = session.round != null, colors = colors) {
            Icon(painterResource(R.drawable.ic_playlist), "列表")
        }
    }
}

@Composable
private fun PlaybackMessage(content: @Composable () -> Unit) {
    Box(Modifier.background(Color.Black.copy(alpha = .78f), MaterialTheme.shapes.large)) { content() }
}

@Composable
private fun SeekPreview(preview: Preview) {
    val delta = (preview.target - preview.range.start) / 1000.0
    PlaybackMessage {
        Column(Modifier.padding(BlitzSpacing.content).widthIn(max = 220.dp).testTag("seek-preview"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
            Text(String.format(Locale.ROOT, "%+.1f 秒", delta), style = MaterialTheme.typography.headlineSmall)
            Text("${time(preview.target)} / ${time(preview.range.duration)}", style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(progress = { preview.target.toFloat() / preview.range.duration },
                color = Color.White, trackColor = Color.White.copy(alpha = .35f), gapSize = 0.dp, drawStopIndicator = {})
        }
    }
}

@Composable
private fun Progress(session: PlaybackSession, input: PlaybackInput, preview: Preview?) {
    val duration = session.duration
    val elapsed = preview?.target ?: session.position.coerceAtMost(duration)
    val fraction = elapsed.toFloat() / duration.coerceAtLeast(1)
    val token = session.input
    val enabled = session.seekable && duration > 0 && !session.ended && session.accepts(token)
    val large = LocalDensity.current.fontScale > 1.3f && duration >= 3600000
    val bar = @Composable { modifier: Modifier ->
        Canvas(modifier.height(BlitzSpacing.touchTarget).testTag("seek-bar")
            .playbackGestures(input, session, absolute = true).semantics {
                contentDescription = "播放进度"
                stateDescription = "${time(elapsed)} / ${time(duration)}"
                progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                if (!enabled) disabled() else setProgress { value ->
                    input.interact()
                    val target = session.seekRange(token)?.target(value, true)
                    target != null && session.seek(token, target)
                }
            }) {
            val radius = 6.dp.toPx()
            val thumb = Offset((size.width * fraction).coerceIn(radius, maxOf(radius, size.width - radius)), center.y)
            val left = Offset(radius, center.y)
            drawLine(Color.White.copy(alpha = .35f), left, Offset(size.width - radius, center.y), 4.dp.toPx(), StrokeCap.Round)
            drawLine(Color.White, left, thumb, 4.dp.toPx(), StrokeCap.Round)
            if (enabled) drawCircle(Color.White, radius, thumb)
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
        Text(time(elapsed), style = MaterialTheme.typography.labelMedium)
        if (large) Spacer(Modifier.weight(1f)) else bar(Modifier.weight(1f))
        Text(time(duration), style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = .8f))
    }
    if (large) bar(Modifier.fillMaxWidth())
}

internal fun time(ms: Long) = if (ms < 3600000) String.format(Locale.ROOT, "%02d:%02d", ms / 60000, ms / 1000 % 60)
    else String.format(Locale.ROOT, "%d:%02d:%02d", ms / 3600000, ms / 60000 % 60, ms / 1000 % 60)
