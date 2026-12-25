@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.blitzfeng.blitzwatch.playback

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommands
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

private val commands = Player.Commands.Builder().addAll(
    Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE,
    Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
    Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
).build()

/** 只把附近的匿名占位项交给控制器。切片取流期间保持会话，不让控制器碰到解码器。 */
internal class PlaybackMedia(context: Context, private val owner: PlaybackSession) :
    SimpleBasePlayer(Looper.getMainLooper()) {
    private data class Press(val device: Int, val key: Int, val time: Long)
    private val recent = linkedSetOf<Press>()
    val session: MediaSession = MediaSession.Builder(context, this)
        .setId("watch")
        .setCallback(object : MediaSession.Callback {
            override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo) =
                MediaSession.ConnectionResult.accept(SessionCommands.EMPTY, commands)

            override fun onMediaButtonEvent(
                session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent,
            ): Boolean {
                val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    ?: return false
                val forward = when (key.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_NEXT -> true
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> false
                    else -> return key.keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                        key.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0 &&
                    recent.add(Press(key.deviceId, key.keyCode, key.downTime))) {
                    if (recent.size > 32) recent.remove(recent.first())
                    owner.mediaStep(this@PlaybackMedia, forward)
                }
                return true
            }
        }).build()

    fun refresh() = invalidateState()

    override fun getState(): State {
        val index = owner.turn?.index ?: 0
        // 循环边界补匿名邻项，否则控制器在首尾会直接丢弃可用的上下条命令。
        val first = if (index == 0 && owner.previous) -1 else (index - 2).coerceAtLeast(0)
        val last = if (index == owner.queueSize - 1 && owner.next) index + 1 else minOf(index + 2, owner.queueSize - 1)
        val items = (first..last).map { i ->
            MediaItemData.Builder(i).setMediaItem(MediaItem.Builder().setMediaId("item-$i").build())
                .apply { if (i == index && owner.duration > 0) setDurationUs(owner.duration * 1000) }
                .build()
        }
        val enabled = commands.buildUpon().apply {
            if (!owner.previous) removeAll(Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            if (!owner.next) removeAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        }.build()
        return State.Builder()
            .setAvailableCommands(enabled)
            .setPlaylist(items)
            .setCurrentMediaItemIndex(index - first)
            .setPlaybackState(owner.player?.playbackState ?: Player.STATE_BUFFERING)
            .setPlayWhenReady(owner.player?.playWhenReady == true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setContentPositionMs(owner.player?.currentPosition ?: 0L)
            .build()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> owner.mediaStep(this, true)
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> owner.mediaStep(this, false)
            else -> Unit
        }
        return Futures.immediateVoidFuture()
    }

    fun close() {
        session.release()
        release()
    }
}
