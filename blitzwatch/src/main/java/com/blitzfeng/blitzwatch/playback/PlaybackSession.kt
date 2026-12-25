@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.blitzfeng.blitzwatch.playback

import android.content.Context
import androidx.compose.runtime.*
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

private object NoAutomaticRetry : DefaultLoadErrorHandlingPolicy(0) {
    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo) = C.TIME_UNSET
}

internal enum class PlaybackError(val message: String) {
    LOGIN("登录已失效，请重新登录网盘"),
    ACCESS("没有视频读取权限"),
    OFFLINE("网络已断开，联网后请重试"),
    NETWORK("网络异常，暂时无法播放"),
    RESOURCE("视频资源不可用"),
    SIGNATURE("临时链接已失效"),
    DECODE("无法解码此视频"),
    CHANGED("视频库已更新，请返回重新选择"),
}

private fun Problem.playbackError() = when (this) {
    Problem.EXPIRED, Problem.LOGIN, Problem.UNLOCK, Problem.ACCOUNT -> PlaybackError.LOGIN
    Problem.DENIED -> PlaybackError.ACCESS
    Problem.NETWORK -> PlaybackError.NETWORK
    Problem.SIGN_EXPIRED -> PlaybackError.SIGNATURE
    else -> PlaybackError.RESOURCE
}

/** 主线程持有单次点播。只有当前播放器的监听器可以提交结果，切片先作废监听器再释放。 */
internal class PlaybackSession(
    private val context: Context,
    private val owner: CoroutineScope,
    private val library: MediaLibraryRepository,
    private val resolve: suspend (HomeRevision, Asset) -> VideoLink,
    private val online: () -> Boolean,
    private val settings: () -> WatchSettings,
) {
    private var selection by mutableStateOf<Selection?>(null)
    private var queue: PlaybackQueue? = null
    private val foreground = MutableStateFlow(false)
    private var load: Job? = null
    private var monitor: Job? = null
    private var calls: StreamCalls? = null
    private var link: VideoLink? = null
    private var budget = RetryBudget()
    private var startPaused = false
    private var listener: Player.Listener? = null

    var player by mutableStateOf<ExoPlayer?>(null)
        private set
    var turn by mutableStateOf<Turn?>(null)
        private set
    var film by mutableStateOf<Film?>(null)
        private set
    var error by mutableStateOf<PlaybackError?>(null)
        private set
    var aspect by mutableFloatStateOf(1f)
        private set
    var frame by mutableStateOf(false)
        private set
    var playing by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(true)
        private set
    var ended by mutableStateOf(false)
        private set
    var wantsPlay by mutableStateOf(true)
        private set
    var position by mutableLongStateOf(0)
        private set
    var duration by mutableLongStateOf(0)
        private set
    val active get() = selection != null
    val previous get() = queue?.previous == true
    val next get() = queue?.next == true

    fun open(request: Selection) {
        val replacing = foreground.value
        close()
        foreground.value = replacing
        selection = request
        startPaused = false
        error = null
        ended = false
        buffering = true
        wantsPlay = true
        position = 0
        duration = 0
        monitor = owner.launch {
            library.state.collect { state ->
                if (state.session != request.session || state.scope != request.revision.scope ||
                    state.revision?.localId != request.revision.localId) {
                    invalidate()
                } else if (queue == null && state.revision != request.revision) {
                    invalidate()
                } else {
                    val previous = film ?: return@collect
                    val latest = runCatching { currentFilm(request, previous.asset.videoId)?.second }.getOrNull()
                    ensureActive()
                    if (previous === film) {
                        if (latest?.asset != previous.asset) invalidate() else film = latest
                    }
                }
            }
        }
        if (error != null) return
        load = owner.launch {
            val result = runCatching { request.resolve(library) }.getOrNull()
            ensureActive()
            if (selection !== request) return@launch
            if (result == null) return@launch invalidate()
            queue = result
            if (startPaused) result.pause()
            startTurn()
        }
    }

    fun enter() {
        if (!active) return
        foreground.value = true
        applyIntent()
    }

    fun leave() {
        if (!foreground.value) return
        foreground.value = false
        if (!settings().resumePlayback || player?.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) {
            startPaused = true
            queue?.pause()
        }
        snapshot()
        player?.pause()
        playing = false
        wantsPlay = queue?.wantsPlay == true
    }

    fun toggle() {
        val current = queue ?: return
        if (!foreground.value || error != null) return
        if (current.wantsPlay) current.pause() else current.play()
        if (current.turn !== turn) startTurn() else applyIntent()
    }

    fun move(forward: Boolean) {
        if (!foreground.value || error == PlaybackError.CHANGED) return
        if (queue?.move(forward) == true) startTurn()
    }

    private fun applyIntent() {
        val current = queue ?: return
        wantsPlay = current.wantsPlay
        val engine = player ?: return
        if (foreground.value && wantsPlay && error == null) {
            if (engine.playbackState == Player.STATE_ENDED) finish(engine, current.turn)
            else engine.play()
        } else engine.pause()
    }

    private fun startTurn() {
        val current = queue ?: return
        turn = current.turn
        film = null
        position = 0
        duration = 0
        aspect = 1f
        ended = false
        wantsPlay = current.wantsPlay
        retry()
    }

    fun retry() {
        if (turn == null || error == PlaybackError.CHANGED) return
        budget = RetryBudget()
        link = null
        prepare(0)
    }

    // 队列冻结后可接纳同库的标签更新，片中重试始终比对原媒体身份。
    private suspend fun currentFilm(request: Selection, id: String): Pair<HomeRevision, Film>? {
        while (true) {
            val state = library.state.value
            val revision = state.revision ?: return null
            if (state.session != request.session || revision.scope != request.revision.scope ||
                revision.localId != request.revision.localId) return null
            val item = library.film(revision, id)
            currentCoroutineContext().ensureActive()
            if (revision != library.state.value.revision) continue
            return if (item?.asset?.videoId == id) revision to item else null
        }
    }

    private fun prepare(wait: Long) {
        val source = turn ?: return
        val request = selection ?: return
        stopAttempt()
        buffering = true
        error = null
        load = owner.launch {
            if (wait > 0) delay(wait)
            foreground.first { it }
            try {
                val (revision, item) = currentFilm(request, source.id) ?: return@launch invalidate()
                if (film?.let { it.asset != item.asset } == true) return@launch invalidate()
                film = item
                if (!online()) return@launch failPlayback(PlaybackError.OFFLINE)
                val signed = link ?: resolve(revision, item.asset)
                ensureActive()
                foreground.first { it }
                if (library.state.value.revision != revision &&
                    currentFilm(request, source.id)?.second?.asset != item.asset) return@launch invalidate()
                foreground.first { it }
                if (!online()) return@launch failPlayback(PlaybackError.OFFLINE)
                link = signed
                buildPlayer(source, signed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ConnectionFailure) {
                ensureActive()
                recover(e.problem)
            } catch (_: Exception) {
                ensureActive()
                failPlayback(PlaybackError.RESOURCE)
            }
        }
    }

    private fun buildPlayer(source: Turn, signed: VideoLink) {
        val group = StreamCalls(signed)
        calls = group
        val media = ProgressiveMediaSource.Factory { VideoDataSource(group.stream()) }
            .setLoadErrorHandlingPolicy(NoAutomaticRetry)
            .createMediaSource(MediaItem.fromUri("watch:///current.mp4"))
        val engine = ExoPlayer.Builder(context)
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        player = engine
        observe(engine, source)
        engine.setMediaSource(media, position)
        engine.prepare()
        applyIntent()
    }

    private fun observe(engine: ExoPlayer, source: Turn) {
        listener?.let(engine::removeListener)
        listener = object : Player.Listener {
            private fun current() = player === engine && source === turn

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (current()) playing = isPlaying && foreground.value
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (current() && !playWhenReady && (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)) {
                    queue?.pause()
                    wantsPlay = false
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (current() && videoSize.height > 0 && videoSize.width > 0) {
                    aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                }
            }

            override fun onRenderedFirstFrame() {
                if (current()) frame = true
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!current()) return
                buffering = playbackState == Player.STATE_BUFFERING
                snapshot()
                if (playbackState == Player.STATE_ENDED) finish(engine, source)
            }

            override fun onPlayerError(error: PlaybackException) = playerFailed(engine, source, error)
        }.also(engine::addListener)
    }

    fun playerFailed(engine: ExoPlayer, source: Turn, error: PlaybackException) {
        if (engine !== player || source !== turn || ended) return
        snapshot()
        val failure = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<StreamFailure>().firstOrNull()
        if (failure != null) recover(failure.problem) else failPlayback(PlaybackError.DECODE)
    }

    fun snapshot() {
        val engine = player ?: return
        if (engine.duration > 0) duration = engine.duration
        if (engine.currentPosition > 0) position = engine.currentPosition
    }

    private fun finish(engine: ExoPlayer, source: Turn) {
        val current = queue ?: return
        if (engine !== player || engine.playbackState != Player.STATE_ENDED ||
            !foreground.value || error != null || source !== turn || current.ended) return
        if (!frame) return failPlayback(PlaybackError.DECODE)
        if (!current.complete(source, settings().playCount)) return
        if (current.ended) {
            ended = true
            wantsPlay = false
            engine.pause()
        } else if (current.turn.index == source.index) {
            // 复用解码器和有效地址。换监听器后，上一遍排队中的结束回调无法再次推进。
            turn = current.turn
            budget = RetryBudget()
            frame = false
            position = 0
            observe(engine, current.turn)
            engine.seekTo(0)
            engine.play()
        } else startTurn()
    }

    private fun recover(problem: Problem) {
        if ((problem == Problem.NETWORK || problem == Problem.SIGN_EXPIRED) && !online()) {
            return failPlayback(PlaybackError.OFFLINE)
        }
        val wait = budget.backoff(problem) ?: return failPlayback(problem.playbackError())
        if (problem == Problem.SIGN_EXPIRED) link = null
        prepare(wait)
    }

    private fun failPlayback(reason: PlaybackError) {
        stopAttempt()
        buffering = false
        error = reason
    }

    private fun invalidate() {
        failPlayback(PlaybackError.CHANGED)
        link = null
        film = null
        queue = null
        turn = null
    }

    private fun stopAttempt() {
        load?.cancel()
        load = null
        val previous = player
        player = null
        listener = null
        calls?.cancel()
        calls = null
        previous?.release()
        playing = false
        frame = false
    }

    fun close() {
        foreground.value = false
        monitor?.cancel()
        monitor = null
        selection = null
        stopAttempt()
        link = null
        queue = null
        turn = null
        film = null
    }
}
