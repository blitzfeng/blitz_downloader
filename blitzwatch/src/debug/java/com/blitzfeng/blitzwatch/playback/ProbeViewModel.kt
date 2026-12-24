package com.blitzfeng.blitzwatch.playback

import android.app.Application
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SurfaceView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import java.lang.ref.WeakReference

internal enum class FocusState(val label: String) {
    NONE("未持有"), GRANTED("已获得"), DUCK("临时降低音量"), TRANSIENT("暂时失去"),
    LOST("已失去"), DENIED("未获准"),
}

internal const val HISTORY_LIMIT = 40

/** 归属检测页的导航项。配置重建只换 Surface，退出时销毁全部媒体资源。 */
internal class ProbeViewModel(application: Application) : AndroidViewModel(application), Player.Listener {
    val player = ExoPlayer.Builder(application).build()
    private val sessionPlayer = SessionPlayer(player) { step, command ->
        if (externalAllowed) switch(step, "会话命令 · $command")
    }
    private val focus = ProbeFocus(application, ::focusChanged)
    private var surface: WeakReference<SurfaceView>? = null
    private var resumePlayback = true
    private var resumeOnGain = false
    private var steering = false
    private var lastEvent = SystemClock.elapsedRealtime()
    val history = mutableStateListOf<String>()

    var session by mutableStateOf<MediaSession?>(null)
        private set
    var foreground by mutableStateOf(false)
        private set
    var focusState by mutableStateOf(FocusState.NONE)
        private set
    var frame by mutableStateOf(false)
        private set
    var aspect by mutableFloatStateOf(1f)
        private set
    var index by mutableIntStateOf(0)
        private set
    var playing by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var released = false
        private set

    init {
        player.addListener(this)
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.setMediaItems((1..3).map {
            MediaItem.Builder().setMediaId("sample-$it").setUri("asset:///video-tap.mp4").build()
        })
        player.prepare()
    }

    fun attach(view: SurfaceView) {
        surface = WeakReference(view)
        frame = false
        player.setVideoSurfaceView(view)
    }

    fun detach(view: SurfaceView) {
        view.keepScreenOn = false
        if (surface?.get() !== view) return
        surface = null
        if (!released) player.clearVideoSurfaceView(view)
    }

    fun enter() {
        if (released || foreground) return
        foreground = true
        record("进入前台")
        if (!failed && focusState != FocusState.LOST && focusState != FocusState.DENIED) {
            if (acquire() && resumePlayback) player.play()
        }
        updateSession()
    }

    fun leave() {
        if (!foreground) return
        // 首帧或刚切片仍在缓冲时也保留用户已发出的播放意图。
        resumePlayback = player.isPlaying ||
            (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING && !failed)
        foreground = false
        resumeOnGain = false
        player.pause()
        surface?.get()?.keepScreenOn = false
        releaseFocus()
        updateSession()
        record("离开前台 · 暂停")
    }

    fun setSteering(enabled: Boolean) {
        steering = enabled
        updateSession()
    }

    private fun acquire(): Boolean {
        if (focusState == FocusState.GRANTED || focusState == FocusState.DUCK) return true
        if (focusState == FocusState.TRANSIENT) return false
        focusState = if (focus.request()) FocusState.GRANTED else FocusState.DENIED
        record("焦点 · ${focusState.label}")
        updateSession()
        return focusState == FocusState.GRANTED
    }

    private fun releaseFocus() {
        focus.release()
        player.volume = 1f
        if (focusState != FocusState.LOST && focusState != FocusState.DENIED) focusState = FocusState.NONE
    }

    private fun focusChanged(change: Int) {
        if (!foreground || released || failed) return
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                focusState = FocusState.LOST
                resumeOnGain = false
                player.pause()
                releaseFocus()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeOnGain = resumeOnGain || player.isPlaying
                focusState = FocusState.TRANSIENT
                player.pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                focusState = FocusState.DUCK
                player.volume = 0.2f
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                focusState = FocusState.GRANTED
                player.volume = 1f
                if (resumeOnGain) player.play()
                resumeOnGain = false
            }
            else -> return
        }
        record("焦点 · ${focusState.label}")
        updateSession()
    }

    private val externalAllowed: Boolean
        get() = canControl(
            steering, foreground, focusState == FocusState.GRANTED || focusState == FocusState.DUCK,
            player.mediaItemCount, failed,
        )

    private fun updateSession() {
        if (!externalAllowed) {
            session?.release()
            session = null
        } else if (session == null) {
            session = createSession(getApplication(), sessionPlayer) { observeKey(it, window = false) }
        }
    }

    fun observeKey(event: KeyEvent, window: Boolean) {
        if (!foreground || event.step == null) return
        val source = if (window) "窗口" else "会话按键"
        val action = when (event.action) {
            KeyEvent.ACTION_DOWN -> "按下"
            KeyEvent.ACTION_UP -> "松开"
            else -> "其他"
        }
        record("$source · ${event.keyCode} $action · 重复 ${event.repeatCount}")
    }

    fun screenStep(step: Step) = switch(step, "屏幕 · ${step.label}")

    private fun switch(step: Step, source: String) {
        if (!foreground || failed) return
        val target = step.target(player.currentMediaItemIndex, player.mediaItemCount, player.playWhenReady)
            ?: return
        record(source)
        player.seekTo(target.index, target.positionMs)
        player.playWhenReady = target.play
    }

    fun toggle() {
        if (!foreground) return
        if (failed) {
            record("屏幕 · 重试")
            failed = false
            player.prepare()
        }
        if (player.playWhenReady || resumeOnGain) {
            record("屏幕 · 暂停")
            resumeOnGain = false
            player.pause()
        } else if (acquire()) {
            record("屏幕 · 播放")
            player.play()
        }
    }

    override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
        val next = player.currentMediaItemIndex
        when (reason) {
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> record("自动切换 · ${index + 1} → ${next + 1}")
            Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> frame = false
            Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> record("单片循环 · ${next + 1}")
            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> {
                frame = false
                record("队列 · ${index + 1} → ${next + 1}")
            }
        }
        index = next
    }

    override fun onRenderedFirstFrame() {
        if (!failed && surface?.get() != null) frame = true
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        if (videoSize.width > 0 && videoSize.height > 0) {
            aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        failed = true
        frame = false
        resumeOnGain = false
        player.pause()
        releaseFocus()
        updateSession()
        record("样片播放失败 · ${error.errorCode}")
    }

    override fun onEvents(player: Player, events: Player.Events) {
        playing = player.isPlaying && foreground && !failed
        surface?.get()?.keepScreenOn = playing
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        // 队列失效时立即撤销会话，不等当前消息循环末尾的合并事件。
        updateSession()
    }

    private fun record(message: String) {
        val now = SystemClock.elapsedRealtime()
        if (history.size >= HISTORY_LIMIT) history.removeAt(history.lastIndex)
        history.add(0, "+${now - lastEvent} ms   $message")
        lastEvent = now
    }

    fun clearHistory() {
        history.clear()
        lastEvent = SystemClock.elapsedRealtime()
    }

    override fun onCleared() = closePlayback()

    fun closePlayback() {
        if (released) return
        leave()
        surface?.get()?.let(::detach)
        player.removeListener(this)
        player.release()
        released = true
        clearHistory()
    }
}
