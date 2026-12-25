package com.blitzfeng.blitzwatch.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat

internal typealias RequestFocus = ((Int) -> Unit) -> (() -> Unit)?

/** 同一申请跨正常连播保留。失焦期间只有原来正在播放的作品能等待恢复。 */
internal class PlaybackFocus(
    private val request: RequestFocus,
    private val playing: () -> Boolean,
    private val changed: () -> Unit,
) {
    private var release: (() -> Unit)? = null
    private var generation = 0L
    var blocked = false
        private set
    var waiting = false
        private set
    var duck = false
        private set
    val controls get() = !blocked && !waiting

    fun acquire(): Boolean {
        if (release != null) return !waiting
        val id = ++generation
        release = request { signal ->
            if (id == generation) {
                when (signal) {
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        waiting = false
                        duck = false
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> duck = true
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        if (waiting || playing()) waiting = true else reset(lost = true)
                    }
                    else -> reset(lost = true)
                }
                changed()
            }
        }
        blocked = release == null
        if (blocked) generation++
        return !blocked
    }

    fun leave(resume: Boolean): Boolean {
        val restore = resume && playing() && controls
        reset()
        return restore
    }

    fun reset(lost: Boolean = blocked || waiting) {
        generation++
        release?.invoke()
        release = null
        blocked = lost
        waiting = false
        duck = false
    }
}

@Suppress("DEPRECATION")
internal fun Context.requestPlaybackFocus(changed: (Int) -> Unit): (() -> Unit)? {
    val manager = getSystemService(AudioManager::class.java)
    val listener = AudioManager.OnAudioFocusChangeListener(changed)
    val abandon: () -> Unit
    val result = if (Build.VERSION.SDK_INT >= 26) {
        // 系统自行降音时不回调 CAN_DUCK，仅收到明确通知才由播放器降音。
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setOnAudioFocusChangeListener(listener).build()
        abandon = { manager.abandonAudioFocusRequest(request) }
        manager.requestAudioFocus(request)
    } else {
        abandon = { manager.abandonAudioFocus(listener) }
        manager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
    }
    if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return null
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) changed(AudioManager.AUDIOFOCUS_LOSS)
        }
    }
    ContextCompat.registerReceiver(this, receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
        ContextCompat.RECEIVER_NOT_EXPORTED)
    return {
        unregisterReceiver(receiver)
        abandon()
    }
}
