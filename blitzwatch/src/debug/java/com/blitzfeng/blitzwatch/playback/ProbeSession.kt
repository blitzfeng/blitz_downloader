package com.blitzfeng.blitzwatch.playback

import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommands
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

internal val KeyEvent.step: Step?
    get() = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT -> Step.NEXT
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> Step.PREVIOUS
        else -> null
    }

@androidx.annotation.OptIn(UnstableApi::class)
private val allowed = Player.Commands.Builder().addAll(
    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
    Player.COMMAND_GET_TIMELINE,
    Player.COMMAND_GET_METADATA,
    Player.COMMAND_SEEK_TO_PREVIOUS,
    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
    Player.COMMAND_SEEK_TO_NEXT,
    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
).build()

/** 样片首尾也能切片。只向会话暴露只读和相邻切换命令，禁止替换队列或跳到任意位置。 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SessionPlayer(
    player: Player,
    private val switch: (Step, String) -> Unit,
) : ForwardingSimpleBasePlayer(player) {
    // 只覆盖命令集，由 Media3 把播放、暂停、进度与队列变更完整同步给控制器。
    override fun getState(): State = super.getState().buildUpon().setAvailableCommands(allowed).build()

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        // 根据原始命令选择相邻项，忽略默认上一条的回到本条起点行为。
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT -> switch(Step.NEXT, "下一条")
            Player.COMMAND_SEEK_TO_PREVIOUS -> switch(Step.PREVIOUS, "上一条")
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> switch(Step.NEXT, "下一项")
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> switch(Step.PREVIOUS, "上一项")
            else -> Unit
        }
        return Futures.immediateVoidFuture()
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun createSession(
    context: Context,
    player: Player,
    observeKey: (KeyEvent) -> Unit,
): MediaSession {
    val presses = PressFilter()
    val callback = object : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ) = MediaSession.ConnectionResult.accept(SessionCommands.EMPTY, allowed)

        override fun onMediaButtonEvent(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent,
        ): Boolean {
            val event = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                ?: return false
            // 防止耳机双击被默认解释为下一条。音量、语音等仍由系统分发。
            val step = event.step ?: return event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                event.keyCode == KeyEvent.KEYCODE_HEADSETHOOK
            observeKey(event)
            // 有效按下交还默认分发，只在 SessionPlayer 消费对应命令。
            return !presses.accept(
                event.deviceId, step, event.downTime, event.action == KeyEvent.ACTION_DOWN, event.repeatCount,
            )
        }
    }
    return MediaSession.Builder(context, player)
        .setCallback(callback)
        .build()
}
