package com.blitz.downloader.activity

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.view.Surface
import android.view.TextureView
import com.blitz.downloader.ui.applyFitTransform

/** 只在弹窗的纹理可用期间持有播放器。播放、暂停及再次定位共用同一个解码器。 */
internal class FramePickerPlayer(
    context: Context,
    private val uri: Uri,
    private val onFirstFrame: () -> Unit,
    private val onEnd: () -> Unit,
    private val onFailure: () -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {
    private var player: MediaPlayer? = null
    private var prepared = false
    private var requested: Long? = null
    private var seeking: Long? = null
    private var started = false
    private var rendered = false
    private var fresh = true
    private val firstFrameTimeout = Runnable { if (requested != null && !rendered) fail() }

    init {
        surfaceTextureListener = this
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        safely {
            val mp = MediaPlayer()
            player = mp
            fresh = true
            val surface = Surface(texture)
            try { mp.setSurface(surface) } finally { surface.release() }
            mp.setVolume(0f, 0f)
            mp.setOnVideoSizeChangedListener { current, w, h ->
                if (current === player) applyFitTransform(this, w, h)
            }
            mp.setOnPreparedListener { current ->
                if (current === player) {
                    prepared = true
                    applyFitTransform(this, current.videoWidth, current.videoHeight)
                    seekIfReady()
                }
            }
            mp.setOnSeekCompleteListener { current ->
                if (current !== player) return@setOnSeekCompleteListener
                val completed = seeking
                seeking = null
                // 快速暂停、换位置、再播放时，旧定位回调不能启动旧画面。
                if (requested != null && requested == completed) {
                    safely {
                        current.start()
                        started = true
                    }
                } else seekIfReady()
            }
            mp.setOnCompletionListener { current ->
                if (current === player && started) {
                    started = false
                    requested = null
                    onEnd()
                }
            }
            mp.setOnErrorListener { current, _, _ ->
                if (current === player) fail()
                true
            }
            mp.setDataSource(context, uri)
            mp.prepareAsync()
        }
    }

    fun play(ms: Long) {
        requested = ms
        rendered = false
        removeCallbacks(firstFrameTimeout)
        postDelayed(firstFrameTimeout, 5000L)
        seekIfReady()
    }

    private fun seekIfReady() {
        val mp = player ?: return
        val ms = requested ?: return
        if (!prepared || seeking != null) return
        val fromStart = fresh && ms == 0L
        fresh = false
        if (fromStart) {
            safely {
                mp.start()
                started = true
            }
            return
        }
        seeking = ms
        safely {
            if (Build.VERSION.SDK_INT >= 26) mp.seekTo(ms, MediaPlayer.SEEK_CLOSEST)
            else mp.seekTo(ms.toInt())
        }
    }

    // 收到实际纹理更新再移开静态预览，避免准备或跳转期间露出空白。
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        if (started && !rendered) {
            rendered = true
            removeCallbacks(firstFrameTimeout)
            onFirstFrame()
        }
    }

    fun position(): Long? {
        if (!started || !rendered) return null
        return try { player?.currentPosition?.toLong() } catch (_: IllegalStateException) {
            fail()
            null
        }
    }

    fun pause() {
        removeCallbacks(firstFrameTimeout)
        requested = null
        if (started) safely { player?.pause() }
        started = false
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        if (prepared) player?.let { applyFitTransform(this, it.videoWidth, it.videoHeight) }
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        if (requested != null) fail() else release()
        return true
    }

    fun release() {
        removeCallbacks(firstFrameTimeout)
        val old = player
        player = null
        requested = null
        seeking = null
        prepared = false
        started = false
        rendered = false
        old?.release()
    }

    private inline fun safely(action: () -> Unit) {
        try { action() } catch (_: Exception) { fail() }
    }

    private fun fail() {
        release()
        onFailure()
    }
}
