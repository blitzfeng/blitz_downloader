package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.playback.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class Preview(val token: Any, val range: SeekRange, val target: Long)

internal fun Modifier.observePlayback(input: PlaybackInput) = pointerInput(input) {
    with(input) { observe() }
}

internal fun Modifier.playbackGestures(input: PlaybackInput, session: PlaybackSession, absolute: Boolean): Modifier {
    val token = session.input
    return pointerInput(input, token, absolute) {
        with(input) { gestures(session, token, absolute) }
    }
}

internal class PlaybackInput(private val scope: CoroutineScope) {
    var hidden by mutableStateOf(false)
    var touching by mutableStateOf(false)
        private set
    var activity by mutableIntStateOf(0)
        private set
    var preview by mutableStateOf<Preview?>(null)
        private set
    private var pending: Job? = null
    var save: (Boolean) -> Unit = {}
    private var firstToken: Any? = null
    private var secondTap = false
    private var multiple = false

    fun interact() {
        activity++
        pending?.cancel()
    }

    // 初始阶段只观察，控件仍优先消费。另一指即使落在不同区域也作废本次拖动。
    suspend fun PointerInputScope.observe() {
        awaitEachGesture {
            awaitFirstDown(false, PointerEventPass.Initial)
            secondTap = pending?.isActive == true
            interact()
            multiple = false
            touching = true
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.size > 1) {
                        multiple = true
                        preview = null
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
            } finally {
                touching = false
            }
        }
    }

    suspend fun PointerInputScope.gestures(session: PlaybackSession, token: Any, absolute: Boolean) {
        val threshold = 48.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val range = session.seekRange(token)
            val lock = DirectionLock(viewConfiguration.touchSlop)
            fun previewAt(x: Float) {
                val fraction = (if (absolute) x else x - down.position.x) / size.width
                val target = range?.target(fraction, absolute) ?: return
                preview = Preview(token, range, target)
            }
            if (absolute) previewAt(down.position.x)
            var held = false
            val timeoutMs = viewConfiguration.longPressTimeoutMillis
            val hold = if (absolute) null else scope.launch {
                delay(timeoutMs)
                if (session.accepts(token) && !multiple) {
                    held = true
                    save(false)
                }
            }
            try {
                while (session.accepts(token)) {
                    val change = awaitPointerEvent().changes.singleOrNull() ?: break
                    if (change.isConsumed || multiple || change.id != down.id || !session.accepts(token)) break
                    val delta = change.position - down.position
                    val axis = lock.update(delta.x, delta.y)
                    change.consume()
                    if (held) break
                    if (axis == Axis.HORIZONTAL || axis == Axis.VERTICAL) hold?.cancel()
                    if (absolute || axis == Axis.HORIZONTAL) previewAt(change.position.x)
                    if (change.pressed) continue
                    when {
                        absolute || axis == Axis.HORIZONTAL ->
                            preview?.let { session.seek(it.token, it.target) }
                        axis == Axis.VERTICAL -> lock.step(delta.y, threshold)?.let(session::move)
                        change.uptimeMillis - down.uptimeMillis >= timeoutMs -> save(false)
                        secondTap -> if (token === firstToken) save(true)
                        else -> {
                            firstToken = token
                            val timeout = viewConfiguration.doubleTapTimeoutMillis
                            // 已经抬手的单击允许在双击等待期内自然换遍，拖动仍严格绑定原遍次。
                            val engine = session.player
                            val intent = session.wantsPlay
                            val interaction = session.interaction
                            pending = scope.launch(Dispatchers.Main.immediate) {
                                delay(timeout)
                                if (session.player === engine && intent == session.wantsPlay &&
                                    session.interaction == interaction && session.accepts(session.input)) tap(session)
                            }
                        }
                    }
                    break
                }
            } finally {
                hold?.cancel()
                if (preview?.token === token) preview = null
            }
        }
    }

    fun tap(session: PlaybackSession) {
        if (hidden) hidden = false else session.toggle()
        activity++
    }
}
