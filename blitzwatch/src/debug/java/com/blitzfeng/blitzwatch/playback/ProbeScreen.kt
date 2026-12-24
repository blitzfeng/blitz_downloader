package com.blitzfeng.blitzwatch.playback

import android.content.pm.ActivityInfo
import android.media.session.MediaController
import android.os.Build
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.Window
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.util.UnstableApi
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.delay

@Composable
internal fun ProbeScreen(
    steeringEnabled: Boolean,
    onBack: () -> Unit,
    model: ProbeViewModel = viewModel(),
) {
    val activity = checkNotNull(LocalActivity.current)
    LifecycleResumeEffect(model) {
        model.enter()
        onPauseOrDispose { model.leave() }
    }
    LaunchedEffect(steeringEnabled) { model.setSteering(steeringEnabled) }
    ObserveWindow(model)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val direction = when {
            maxWidth > maxHeight -> "横屏"
            maxWidth < maxHeight -> "竖屏"
            else -> "方屏"
        }
        val request = if (activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            "请求竖屏" else "跟随系统"
        val info = "$request · 实际$direction · ${maxWidth.value.toInt()} × ${maxHeight.value.toInt()} dp"
        ProbeContent(model, steeringEnabled, info, maxWidth > maxHeight && maxWidth >= 540.dp, onBack)
    }
}

@Composable
private fun ProbeContent(
    model: ProbeViewModel,
    steeringEnabled: Boolean,
    info: String,
    landscape: Boolean,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = BlitzSpacing.inline),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onBack, Modifier.size(BlitzSpacing.touchTarget)) {
                Icon(painterResource(R.drawable.ic_back), "返回设置")
            }
            Text("按键检测", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Text(
                "样片 ${model.index + 1} / 3", style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(end = BlitzSpacing.inline),
            )
        }
        if (landscape) {
            Row(Modifier.fillMaxSize()) {
                Playback(model, Modifier.weight(1.2f))
                Diagnostics(model, steeringEnabled, info, Modifier.weight(1f))
            }
        } else {
            Playback(model, Modifier.weight(3f))
            Diagnostics(model, steeringEnabled, info, Modifier.weight(2f))
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun ObserveWindow(model: ProbeViewModel) {
    val activity = checkNotNull(LocalActivity.current)
    DisposableEffect(activity, model) {
        val window = activity.window
        val previous = window.callback
        val observer = object : Window.Callback by previous {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                model.observeKey(event, window = true)
                return previous.dispatchKeyEvent(event)
            }
        }
        window.callback = observer
        onDispose { if (window.callback === observer) window.callback = previous }
    }
    val session = model.session
    DisposableEffect(activity, session) {
        val previous = activity.mediaController
        if (session != null) activity.mediaController = MediaController(activity, session.platformToken)
        onDispose { activity.mediaController = previous }
    }
}

@Composable
private fun Playback(model: ProbeViewModel, modifier: Modifier) {
    Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black), contentAlignment = Alignment.Center) {
            AndroidView(
                factory = { SurfaceView(it).also(model::attach) },
                modifier = Modifier.aspectRatio(model.aspect).testTag("video"),
                onRelease = { model.detach(it) },
                update = { it.keepScreenOn = model.playing },
            )
        }
        Progress(model)
        Row(
            Modifier.padding(vertical = BlitzSpacing.inline),
            horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.content),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StepButton(Step.PREVIOUS, R.drawable.ic_previous, model)
            Button(
                onClick = model::toggle, modifier = Modifier.height(56.dp).widthIn(min = 104.dp),
                enabled = model.focusState != FocusState.TRANSIENT,
            ) {
                Text(if (model.failed) "重试" else if (model.playing) "暂停" else "播放")
            }
            StepButton(Step.NEXT, R.drawable.ic_next, model)
        }
    }
}

@Composable
private fun StepButton(step: Step, icon: Int, model: ProbeViewModel) {
    FilledTonalIconButton(
        onClick = { model.screenStep(step) },
        modifier = Modifier.size(BlitzSpacing.touchTarget), enabled = !model.failed,
    ) { Icon(painterResource(icon), step.label) }
}

@Composable
private fun Progress(model: ProbeViewModel) {
    var position by remember { mutableLongStateOf(0L) }
    LaunchedEffect(model, model.foreground, model.playing, model.index) {
        do {
            if (model.released) break
            position = model.player.currentPosition
            delay(150)
        } while (model.playing)
    }
    val duration = model.player.duration.coerceAtLeast(0)
    // 循环边界处底层时钟可能短暂超过片长，显示值与进度条保持一致。
    val displayed = position.coerceIn(0L, duration)
    LinearProgressIndicator(
        progress = { if (duration > 0) displayed.toFloat() / duration else 0f },
        modifier = Modifier.fillMaxWidth(),
    )
    Row(
        Modifier.fillMaxWidth().padding(horizontal = BlitzSpacing.content).padding(top = BlitzSpacing.inline),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        val status = when {
            model.failed -> "样片播放失败"
            model.frame -> "首帧已显示"
            else -> "等待首帧"
        }
        Text(
            status, style = MaterialTheme.typography.bodySmall,
            color = if (model.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
        )
        Text(
            "$displayed / $duration ms", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("position"),
        )
    }
}

@Composable
private fun Diagnostics(model: ProbeViewModel, steering: Boolean, window: String, modifier: Modifier) {
    Surface(
        modifier.fillMaxSize().padding(horizontal = BlitzSpacing.content).padding(bottom = BlitzSpacing.inline),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.padding(horizontal = BlitzSpacing.content)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("检测记录", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = model::clearHistory, modifier = Modifier.height(BlitzSpacing.touchTarget)) {
                    Text("清空")
                }
            }
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(bottom = BlitzSpacing.content),
                verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
            ) {
                val focus = model.focusState.label
                val page = if (model.foreground) "前台" else "后台"
                val session = if (!steering) "方控已关闭" else if (model.session == null) "会话停用" else "会话可用"
                Text(
                    "Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}\n$window\n$page · 焦点$focus · $session",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (model.history.isEmpty()) {
                    Text("暂无记录", style = MaterialTheme.typography.bodyMedium)
                }
                model.history.forEach {
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
