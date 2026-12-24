package com.blitzfeng.blitzwatch.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

/** 样片没有音轨，显式申请并观察一次媒体焦点，ExoPlayer 不再代管。 */
internal class ProbeFocus(context: Context, private val changed: (Int) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private var abandon: (() -> Unit)? = null
    private var active: AudioManager.OnAudioFocusChangeListener? = null

    @Suppress("DEPRECATION")
    fun request(): Boolean {
        if (abandon != null) return true
        val listener = object : AudioManager.OnAudioFocusChangeListener {
            override fun onAudioFocusChange(change: Int) {
                // 配置重建后，旧申请可能还有已排队的系统回调。
                if (this === active) changed(change)
            }
        }
        val result = if (Build.VERSION.SDK_INT >= 26) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build(),
                )
                .setOnAudioFocusChangeListener(listener)
                .build()
            abandon = { manager.abandonAudioFocusRequest(request) }
            manager.requestAudioFocus(request)
        } else {
            abandon = { manager.abandonAudioFocus(listener) }
            manager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) abandon = null
        else active = listener
        return abandon != null
    }

    fun release() {
        active = null
        abandon?.invoke()
        abandon = null
    }
}
