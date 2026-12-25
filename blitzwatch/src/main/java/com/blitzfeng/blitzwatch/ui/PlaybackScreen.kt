package com.blitzfeng.blitzwatch.ui

import android.view.TextureView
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.PlayCount
import com.blitzfeng.blitzwatch.playback.PlaybackError
import com.blitzfeng.blitzwatch.playback.PlaybackSession
import com.blitzfeng.core.designsystem.BlitzSpacing
import java.util.Locale
import kotlinx.coroutines.delay

private val topShade = Brush.verticalGradient(listOf(Color.Black.copy(alpha = .8f), Color.Transparent))
private val bottomShade = Brush.verticalGradient(
    0f to Color.Transparent, .35f to Color.Black.copy(alpha = .72f), 1f to Color.Black.copy(alpha = .96f),
)

@Composable
internal fun PlaybackScreen(
    session: PlaybackSession, car: Boolean, state: WatchState,
    onCount: (PlayCount) -> Unit, back: () -> Unit, login: () -> Unit,
) {
    LifecycleResumeEffect(session) {
        session.enter()
        onPauseOrDispose { session.leave() }
    }
    var editing by rememberSaveable { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().background(Color.Black).testTag("playback"), contentAlignment = Alignment.Center) {
        // 同一作品重试时保留原画面。切片和退出销毁旧纹理，避免串帧。
        val asset = session.film?.asset
        if (asset != null) key(asset) {
            AndroidView(
                factory = { TextureView(it) },
                modifier = Modifier.aspectRatio(session.aspect).testTag("playback-video"),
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
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().background(topShade).padding(BlitzSpacing.inline),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(back) { Icon(painterResource(R.drawable.ic_back), "返回首页", tint = Color.White) }
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold)
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Feedback(session, state.writeFailed, login)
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
                                Text(film.title.ifBlank { "暂无描述" }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = if (car) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold)
                                Text("@${film.author.ifBlank { "未知作者" }}" + film.tags.joinToString("") { "  #$it" },
                                    style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Progress(session)
                    Controls(session, car)
                }
            }
        }
    }
    if (editing) PlayCountSheet(state.settings?.playCount ?: PlayCount(), onCount) { editing = false }
}

@Composable
private fun Feedback(session: PlaybackSession, writeFailed: Boolean, login: () -> Unit) {
    val problem = session.error
    val message = when {
        problem != null -> problem.message
        writeFailed -> "设置未保存，请重新选择"
        session.ended -> "已播放完毕"
        session.buffering && session.frame -> "缓冲中"
        session.buffering || !session.frame -> "正在准备视频"
        !session.playing -> "已暂停"
        else -> return
    }
    Surface(shape = MaterialTheme.shapes.large, color = Color.Black.copy(alpha = .78f), contentColor = Color.White) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(BlitzSpacing.content),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(message, style = MaterialTheme.typography.bodyLarge)
            if (problem != null && problem != PlaybackError.CHANGED) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                    if (problem == PlaybackError.LOGIN) Button(login) { Text("重新登录") }
                    Button(session::retry) { Text("重试") }
                    if (session.next) TextButton({ session.move(true) }) { Text("跳过", color = Color.White) }
                }
            }
        }
    }
}

@Composable
private fun Controls(session: PlaybackSession, car: Boolean) {
    val colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White,
        disabledContentColor = Color.White.copy(alpha = .38f))
    val active = session.turn != null && session.error == null
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.section, if (car) Alignment.Start else Alignment.CenterHorizontally)) {
        IconButton({ session.move(false) }, enabled = session.previous, colors = colors) {
            Icon(painterResource(R.drawable.ic_previous), "上一条", Modifier.size(36.dp))
        }
        FilledIconButton(session::toggle, modifier = Modifier.size(if (car) 64.dp else 58.dp), enabled = active,
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.White, contentColor = Color.Black)) {
            val pause = session.wantsPlay && active
            Icon(painterResource(if (pause) R.drawable.ic_pause else R.drawable.ic_play),
                if (session.ended) "重新播放" else if (pause) "暂停" else "播放", Modifier.size(32.dp))
        }
        IconButton({ session.move(true) }, enabled = session.next, colors = colors) {
            Icon(painterResource(R.drawable.ic_next), "下一条", Modifier.size(36.dp))
        }
    }
}

@Composable
private fun Progress(session: PlaybackSession) {
    LaunchedEffect(session.playing) {
        while (session.playing) {
            session.snapshot()
            delay(200)
        }
        session.snapshot()
    }
    val duration = session.duration
    val elapsed = session.position.coerceAtMost(duration)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
        Text(time(elapsed), style = MaterialTheme.typography.labelMedium)
        LinearProgressIndicator(progress = { elapsed.toFloat() / duration.coerceAtLeast(1) },
            modifier = Modifier.weight(1f), color = Color.White, trackColor = Color.White.copy(alpha = .35f),
            gapSize = 0.dp, drawStopIndicator = {})
        Text(time(duration), style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = .8f))
    }
}

private fun time(ms: Long) = String.format(Locale.ROOT, "%02d:%02d", ms / 60_000, ms / 1000 % 60)
