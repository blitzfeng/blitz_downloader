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
    OFFLINE("当前列表暂无可播放的视频"),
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
    private val resolve: suspend (HomeRevision, Asset) -> StreamTarget,
    private val online: () -> Boolean,
    private val settings: () -> WatchSettings,
    val cache: PlaybackCache = PlaybackCache.get(context),
    private val route: () -> Route = { if (online()) Route.OTHER else Route.NONE },
    private val traffic: Traffic? = null,
    val copies: LocalCopies = NoCopies,
    requestFocus: RequestFocus = context::requestPlaybackFocus,
) {
    private var selection by mutableStateOf<Selection?>(null)
    private var queue: PlaybackQueue? = null
    var round by mutableStateOf<Round?>(null)
        private set
    var resolution by mutableStateOf<String?>(null)
        private set
    var saveFailed by mutableStateOf(false)
        private set
    private var writer: Any? = null
    private var watched: Turn? = null
    private var expected: PlaybackPoint? = null
    private var periodic: Job? = null
    private var intent = PlayIntent.PLAY
    var startupDecided = false
        private set
    fun cancelStartup() { startupDecided = true }

    private fun confirmWatching() {
        val source = turn ?: return
        if (watched === source || !frame || !foreground.value || !playing ||
            player?.isPlaying != true || error != null || ended) return
        watched = source
        intent = PlayIntent.PLAY
        checkpoint()
        periodic?.cancel()
        periodic = owner.launch {
            while (true) {
                delay(5000)
                if (playing && foreground.value && watched === source) checkpoint()
            }
        }
    }

    private fun checkpoint() {
        val source = watched ?: return
        val activeRound = round ?: return
        val asset = film?.asset ?: return
        val request = selection ?: return
        val token = writer ?: return
        if (source !== turn || source.id != asset.videoId) return
        snapshot()
        // 下一片未出帧时仍接续旧片。容器尾部可能已没有可解码的视频帧。
        val safePosition = if (intent != PlayIntent.ENDED && duration > 0 &&
            (player?.playbackState == Player.STATE_ENDED || position >= duration)) {
            (duration - 1000).coerceAtLeast(0)
        } else position
        val point = PlaybackPoint(asset.localId, RECENT, activeRound.key, activeRound.source, activeRound.shuffled,
            source.id, asset.sha256, asset.size, source.index, activeRound.ids.size, source.pass,
            safePosition, intent, System.currentTimeMillis(), activeRound.origin)
        val result = library.viewing.record(token, request.session, point, activeRound,
            localCopy = held?.film?.asset == asset, verified = held?.film?.asset)
        owner.launch {
            val saved = runCatching { result.await() }.getOrDefault(false)
            if (writer === token) saveFailed = !saved
        }
    }

    suspend fun flush() = library.viewing.flush()

    fun modes() {
        val current = queue ?: return
        val options = settings()
        if (loop != options.loop || current.round.shuffled != options.shuffle || options.playCount.times == null) {
            stopNext()
        }
        current.modes(options.shuffle, options.loop)
        loop = options.loop
        if (round !== current.round) {
            round = current.round
            checkpoint()
        }
        updateMedia()
    }
    private val foreground = MutableStateFlow(false)
    private var load: Job? = null
    private var monitor: Job? = null
    private var transfer: Transfer? = null
    private class Signature { @Volatile var link: StreamTarget? = null }
    private var signature = Signature()
    private var scheduler: Job? = null
    private var nextJob: Job? = null
    private var nextTransfer: Transfer? = null
    private var target: String? = null
    private val mobile = MobileNotice()
    private var noticeJob: Job? = null
    var notice by mutableStateOf<String?>(null)
        private set
    var car = false
    var offlineIds by mutableStateOf<List<String>>(emptyList())
        private set
    var checkingCopies by mutableStateOf(false)
        private set
    private var direction = true
    private val rejected = mutableSetOf<String>()
    private var offlineOnly = false
    private var held: LocalCopy? = null
    val usingCopy get() = held != null
    private var local: LocalCopy? = null
    private var limited = false

    private fun inform(text: String) {
        noticeJob?.cancel()
        notice = text
        noticeJob = owner.launch {
            delay(3000)
            notice = null
        }
    }

    private fun stopNext() {
        target = null
        nextTransfer?.cancel()
        nextTransfer = null
        nextJob?.cancel()
        nextJob = null
    }

    private fun authorized(request: Selection): Boolean {
        val state = library.state.value
        return !state.loginRequired && state.session == request.session && state.scope == request.revision.scope &&
            state.revision?.localId == request.revision.localId
    }

    private fun newTransfer(request: Selection, asset: Asset, prefetch: Boolean, signed: Signature): Transfer {
        lateinit var task: Transfer
        var lastRead = -1000L
        task = Transfer(cache, request.revision.scope, asset, reserve(cache.carDevice), prefetch, turn?.pass ?: 1,
            traffic, online, { authorized(request) }, onNetwork = {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastRead >= 200) {
                    lastRead = now
                    val network = route()
                    owner.launch {
                        if (task === transfer || task === nextTransfer) {
                            mobile.update(network, true, car)?.let(::inform)
                        }
                    }
                }
            }, restricted = {
                owner.launch {
                    if (task === transfer && !limited) {
                        limited = true
                        inform("缓存写入受限，继续在线播放")
                    }
                }
            }) {
            val (revision, item) = currentFilm(request, asset.videoId) ?: fail(Problem.MISSING)
            if (item.asset != asset) fail(Problem.DAMAGED)
            signed.link ?: resolve(revision, asset).also {
                currentCoroutineContext().ensureActive()
                if (currentFilm(request, asset.videoId)?.second?.asset != asset) fail(Problem.DAMAGED)
                signed.link = it
            }
        }
        return task
    }

    private fun schedule(request: Selection) {
        scheduler = owner.launch {
            while (isActive) {
                delay(200)
                val engine = player
                val network = route()
                mobile.update(network, false, car)
                val remainingReady = held != null || transfer?.complete == true ||
                    engine != null && engine.duration > 0 && engine.bufferedPosition >= engine.duration
                val buffered = engine?.let { it.bufferedPosition - it.currentPosition } ?: 0
                cache.blocked = foreground.value && wantsPlay && !ended && error == null &&
                    !remainingReady && !allowNext(!cache.blocked, playing && frame && !buffering, buffered, false)
                val stable = foreground.value && playing && frame && !buffering && !ended && error == null &&
                    engine != null && engine.isPlaying && network != Route.NONE && !offlineOnly &&
                    cache.limit > 0 && (held != null || transfer?.generation == cache.epoch) && !limited
                val id = if (stable && request.revision.scope.homeSource == null &&
                    request.revision.scope.shortLibraryId == null) queue?.preview(settings().playCount) else null
                if (id == null || engine == null) {
                    if (buffering && transfer?.complete != true || !foreground.value || network == Route.NONE || !wantsPlay ||
                        ended || error != null || cache.limit == 0L || settings().playCount.times == null ||
                        transfer?.generation != cache.epoch || limited || focus.waiting) stopNext()
                    continue
                }
                if (!allowNext(target == id, stable, buffered, remainingReady)) {
                    stopNext()
                    continue
                }
                if (target == id) continue
                stopNext()
                target = id
                nextJob = launch {
                    try {
                        val (revision, item) = currentFilm(request, id) ?: return@launch
                        if (videoKey(revision.scope, item.asset) == transfer?.key ||
                            copyFor(revision, id, null) != null) return@launch
                        val task = newTransfer(request, item.asset, true, Signature())
                        nextTransfer = task
                        withContext(Dispatchers.IO) { task.fill() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // 预取失败不消耗当前作品的重试预算，也不自动轮询失效资源。
                    }
                }
            }
        }
    }
    private var budget = RetryBudget()
    private var startPaused = false
    private var listener: Player.Listener? = null

    private val focus = PlaybackFocus(requestFocus, { playing }, ::focusChanged)

    var interrupted by mutableStateOf(false)
        private set

    private fun focusChanged() {
        if (!focus.controls) interaction++
        interrupted = focus.waiting
        if (focus.blocked) queue?.pause()
        intent = when {
            !focus.controls -> PlayIntent.INTERRUPTED
            queue?.wantsPlay == true -> PlayIntent.PLAY
            else -> intent
        }
        checkpoint()
        applyIntent()
    }
    private var normalVolume: Float? = null
    private var media by mutableStateOf<PlaybackMedia?>(null)
    val mediaSession get() = media?.session
    val queueSize get() = queue?.size ?: 0
    var interaction by mutableIntStateOf(0)
        private set
    var input by mutableStateOf(Any())
        private set
    var seekable by mutableStateOf(false)
        private set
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
    private var loop by mutableStateOf(false)
    val previous get() = turn != null && (loop || queue?.previous == true)
    val next get() = turn != null && (loop || queue?.next == true)

    fun open(request: Selection) {
        cancelStartup()
        val replacing = foreground.value
        close()
        foreground.value = replacing
        focus.reset(lost = false)
        selection = request
        direction = true
        offlineOnly = false
        offlineIds = emptyList()
        schedule(request)
        writer = library.viewing.begin()
        saveFailed = false
        expected = request.resume
        startPaused = request.cold && expected?.intent != PlayIntent.PLAY
        intent = if (startPaused) PlayIntent.PAUSED else PlayIntent.PLAY
        error = null
        ended = false
        buffering = true
        wantsPlay = !startPaused
        position = 0
        duration = 0
        monitor = owner.launch {
            library.state.collect { state ->
                if (state.loginRequired || state.session != request.session || state.scope != request.revision.scope ||
                    state.revision?.localId != request.revision.localId) {
                    invalidate()
                } else if (queue == null && state.revision != request.revision) {
                    invalidate()
                } else {
                    stopNext()
                    val previous = film ?: return@collect
                    val latest = runCatching { currentFilm(request, previous.asset.videoId)?.second }.getOrNull()
                    ensureActive()
                    if (previous === film) {
                        if (held != null) {
                            if (latest != null) film = latest.copy(asset = previous.asset)
                            return@collect
                        }
                        if (latest?.asset != previous.asset) invalidate() else film = latest
                    }
                }
            }
        }
        if (error != null) return
        load = owner.launch {
            val result = runCatching { request.resolve(library, settings()) }.getOrNull()
            ensureActive()
            if (selection !== request) return@launch
            if (result == null) return@launch invalidate()
            queue = result
            offlineOnly = result.round.source == OFFLINE_SOURCE && result.round.origin == null
            loop = settings().loop
            result.modes(settings().shuffle, settings().loop)
            if (startPaused) result.pause()
            startTurn(expected?.positionMs ?: 0L)
        }
    }

    fun enter() {
        if (!active) return
        foreground.value = true
        input = Any()
        applyIntent()
    }

    fun leave() {
        if (!foreground.value) return
        foreground.value = false
        stopNext()
        interaction++
        input = Any()
        if (!focus.leave(settings().resumePlayback)) {
            startPaused = true
            queue?.pause()
        }
        checkpoint()
        snapshot()
        player?.pause()
        playing = false
        wantsPlay = queue?.wantsPlay == true
        updateMedia()
    }

    fun toggle() {
        val current = queue ?: return
        if (!foreground.value || error != null) return
        interaction++
        if (current.wantsPlay) {
            stopNext()
            current.pause()
            intent = PlayIntent.PAUSED
            focus.reset()
        } else {
            current.play()
            intent = PlayIntent.PLAY
        }
        if (current.turn !== turn) startTurn() else {
            applyIntent()
            checkpoint()
        }
    }

    fun move(forward: Boolean) = change { move(forward).also { if (it) direction = forward } }
    fun jump(id: String) = change { jump(id).also { if (it) direction = true } }

    private fun change(action: PlaybackQueue.() -> Boolean) {
        if (!foreground.value || error == PlaybackError.CHANGED) return
        interaction++
        if (queue?.action() == true) {
            checkpoint()
            expected = null
            if (focus.waiting) {
                focus.reset()
                queue?.pause()
            }
            startTurn()
        }
    }

    private fun mediaAllowed() = foreground.value && queue != null && !ended && error == null &&
        settings().steeringEnabled && focus.controls

    fun mediaStep(source: PlaybackMedia, forward: Boolean) {
        if (source === media && mediaAllowed()) move(forward)
    }

    fun updateMedia() {
        if (!mediaAllowed()) {
            val old = media
            media = null
            old?.close()
        } else if (media == null) {
            media = PlaybackMedia(context, this)
        } else media?.refresh()
    }

    fun accepts(token: Any) = input === token && foreground.value && active

    fun seekRange(token: Any): SeekRange? {
        val engine = player ?: return null
        if (!accepts(token) || ended || error != null || !engine.isCurrentMediaItemSeekable ||
            engine.duration <= 0 || engine.playbackState == Player.STATE_ENDED) return null
        return SeekRange(engine.currentPosition, engine.duration)
    }

    fun seek(token: Any, target: Long): Boolean {
        val range = seekRange(token) ?: return false
        val engine = player ?: return false
        stopNext()
        cache.blocked = true
        engine.seekTo(target.coerceIn(0, range.duration - 1))
        snapshot()
        checkpoint()
        media?.refresh()
        return true
    }

    private fun applyIntent() {
        val current = queue ?: return
        val engine = player
        if (engine != null) {
            if (focus.duck && normalVolume == null) {
                normalVolume = engine.volume
                engine.volume *= .2f
            } else if (!focus.duck) {
                normalVolume?.let { engine.volume = it }
                normalVolume = null
            }
            if (foreground.value && current.wantsPlay && error == null && !focus.waiting) {
                if (!focus.acquire()) {
                    current.pause()
                    intent = PlayIntent.INTERRUPTED
                    engine.pause()
                    val saved = expected
                    if (watched == null && saved?.intent == PlayIntent.PLAY) {
                        library.viewing.interrupt(requireNotNull(writer), requireNotNull(selection).session, saved)
                    } else checkpoint()
                } else if (engine.playbackState == Player.STATE_ENDED) {
                    finish(engine, current.turn)
                } else engine.play()
            } else engine.pause()
        }
        interrupted = focus.waiting
        wantsPlay = current.wantsPlay
        updateMedia()
    }

    private fun startTurn(start: Long = 0) {
        cache.blocked = true
        interrupted = false
        val current = queue ?: return
        watched = null
        periodic?.cancel()
        round = current.round
        resolution = null
        turn = current.turn
        film = null
        position = start
        duration = 0
        aspect = 1f
        ended = false
        wantsPlay = current.wantsPlay
        retry()
    }

    fun retry() {
        if (turn == null || error == PlaybackError.CHANGED) return
        budget = RetryBudget()
        signature = Signature()
        rejected.clear()
        local = null
        limited = false
        prepare(0)
    }

    // 队列冻结后可接纳同库的标签更新，片中重试始终比对原媒体身份。
    private suspend fun currentFilm(request: Selection, id: String): Pair<HomeRevision, Film>? {
        while (true) {
            val state = library.state.value
            val revision = state.revision ?: return null
            if (state.loginRequired || state.session != request.session || revision.scope != request.revision.scope ||
                revision.localId != request.revision.localId) return null
            val item = library.film(revision, id)
            currentCoroutineContext().ensureActive()
            if (revision != library.state.value.revision) continue
            return if (item?.asset?.videoId == id) revision to item else null
        }
    }

    private suspend fun copyFor(
        revision: HomeRevision, id: String, required: Film?, point: PlaybackPoint? = null,
    ): LocalCopy? = withContext(Dispatchers.IO) {
        copies.find(revision, id)?.takeIf { it.matches(revision, id, required, point) }
    }

    fun playOffline() {
        if (offlineIds.isEmpty() || error != PlaybackError.OFFLINE) return
        queue = PlaybackQueue.start(offlineIds, offlineIds.first(), settings().shuffle, settings().loop, OFFLINE_SOURCE)
        expected = null
        direction = true
        offlineOnly = true
        startTurn()
    }

    private suspend fun canPlay(request: Selection, id: String): Film? {
        val current = currentFilm(request, id)
        val revision = library.state.value.revision ?: return null
        if (!authorized(request)) return null
        local = copyFor(revision, id, film?.takeIf { it.asset.videoId == id }, expected)
        local?.let { return it.film }
        if (offlineOnly || current == null) return null
        val item = current.second
        if (online()) return item
        return withContext(Dispatchers.IO) {
            item.takeIf { cache.coverage(videoKey(revision.scope, it.asset), it.asset.size)?.complete == true }
        }
    }

    private suspend fun selectPlayable(request: Selection): Film? {
        val current = queue ?: return null
        val id = current.turn.id
        if (id !in rejected) canPlay(request, id)?.let { return it }
        if (online() && !offlineOnly && current.round.origin == null) return null
        rejected += id
        val order = current.round
        for (candidate in current.candidates(direction)) {
            if (candidate.id in rejected) continue
            val item = canPlay(request, candidate.id)
            currentCoroutineContext().ensureActive()
            if (order !== current.round) return selectPlayable(request)
            if (item == null) {
                rejected += candidate.id
                continue
            }
            current.accept(candidate)
            expected = null
            round = current.round
            turn = current.turn
            film = null
            resolution = null
            position = 0
            duration = 0
            signature = Signature()
            budget = RetryBudget()
            return item
        }
        return null
    }

    private fun prepare(wait: Long) {
        val request = selection ?: return
        stopAttempt()
        buffering = true
        error = null
        updateMedia()
        load = owner.launch {
            if (wait > 0 && online()) delay(wait)
            foreground.first { it }
            try {
                val item = selectPlayable(request)
                ensureActive()
                if (!authorized(request)) return@launch invalidate()
                if (item == null) {
                    if (online() && !offlineOnly && round?.origin == null) return@launch failPlayback(PlaybackError.RESOURCE)
                    val revision = library.state.value.revision ?: return@launch invalidate()
                    return@launch showOffline(request, revision)
                }
                if (expected?.matches(item.asset) == false) return@launch failPlayback(PlaybackError.RESOURCE)
                if (film?.let { !it.asset.sameVersion(item.asset) } == true) return@launch invalidate()
                film = item
                foreground.first { it }
                if (!authorized(request)) return@launch invalidate()
                buildPlayer(requireNotNull(turn), request, item)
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

    // 立即停下并展示提示。只探测到第一条有效副本，余下候选在播放前逐条核验。
    private fun showOffline(request: Selection, revision: HomeRevision) {
        failPlayback(PlaybackError.OFFLINE)
        checkingCopies = true
        load = owner.launch {
            try {
                val ids = copies.ids(revision).distinct()
                val first = ids.indexOfFirst { id ->
                    ensureActive()
                    copyFor(revision, id, null) != null
                }
                ensureActive()
                if (first >= 0 && authorized(request)) offlineIds = ids.drop(first)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 保留原队列与重试入口。
            } finally {
                if (isActive) checkingCopies = false
            }
        }
    }

    private fun buildPlayer(source: Turn, request: Selection, item: Film) {
        val copy = local
        val media = if (copy != null) {
            check(copy.retain())
            held = copy
            ProgressiveMediaSource.Factory(androidx.media3.datasource.FileDataSource.Factory())
                .setLoadErrorHandlingPolicy(NoAutomaticRetry)
                .createMediaSource(MediaItem.fromUri(android.net.Uri.fromFile(copy.file)))
        } else {
            val task = newTransfer(request, item.asset, false, signature)
            transfer = task
            ProgressiveMediaSource.Factory { VideoDataSource(SegmentReader(task)) }
                .setLoadErrorHandlingPolicy(NoAutomaticRetry)
                .createMediaSource(MediaItem.fromUri("watch:///current.mp4"))
        }
        val engine = ExoPlayer.Builder(context)
            .setAudioAttributes(AudioAttributes.DEFAULT, false)
            .build()
        input = Any()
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
                if (current()) {
                    playing = isPlaying && foreground.value
                    if (playing) {
                        intent = PlayIntent.PLAY
                        confirmWatching()
                    }
                }
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (current()) {
                    seekable = engine.isCurrentMediaItemSeekable && engine.duration > 0
                    media?.refresh()
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (current() && videoSize.height > 0 && videoSize.width > 0) {
                    aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    resolution = "${videoSize.width} × ${videoSize.height}"
                }
            }

            override fun onRenderedFirstFrame() {
                if (current()) {
                    frame = true
                    confirmWatching()
                }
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
        if ((!online() || offlineOnly) && (failure == null || failure.problem == Problem.NETWORK)) {
            skipUnavailable()
        } else if (failure != null) recover(failure.problem) else failPlayback(PlaybackError.DECODE)
    }

    fun snapshot() {
        val engine = player ?: return
        if (engine.duration > 0) duration = engine.duration
        if (engine.playerError == null || engine.currentPosition > 0) position = engine.currentPosition.coerceAtLeast(0)
    }

    private fun finish(engine: ExoPlayer, source: Turn) {
        val current = queue ?: return
        if (engine !== player || engine.playbackState != Player.STATE_ENDED ||
            !foreground.value || focus.waiting || error != null || source !== turn || current.ended) return
        if (!frame) return failPlayback(PlaybackError.DECODE)
        direction = true
        if (!current.complete(source, settings().playCount)) return
        if (current.ended || selection?.revision?.scope?.homeSource != null) intent = PlayIntent.ENDED
        checkpoint()
        watched = null
        periodic?.cancel()
        expected = null
        input = Any()
        if (current.ended) {
            focus.reset()
            ended = true
            stopNext()
            releaseTransfer()
            wantsPlay = false
            engine.pause()
            updateMedia()
        } else if (current.turn.id == source.id) {
            // 复用解码器和有效地址。换监听器后，上一遍排队中的结束回调无法再次推进。
            turn = current.turn
            round = current.round
            transfer?.pass = current.turn.pass
            budget = RetryBudget()
            frame = false
            position = 0
            observe(engine, current.turn)
            engine.seekTo(0)
            engine.play()
        } else startTurn()
    }

    private fun skipUnavailable() {
        val source = turn ?: return
        if (watched != null) {
            intent = PlayIntent.INTERRUPTED
            checkpoint()
            watched = null
            periodic?.cancel()
        }
        val request = selection ?: return
        val revision = library.state.value.revision ?: return invalidate()
        val current = film
        val hadCopy = local != null
        stopAttempt()
        load = owner.launch {
            val fallback = if (hadCopy) null else copyFor(revision, source.id, current)
            ensureActive()
            if (selection !== request || turn !== source) return@launch
            if (fallback == null) rejected += source.id
            prepare(0)
        }
    }

    private fun recover(problem: Problem) {
        if ((problem == Problem.NETWORK || problem == Problem.SIGN_EXPIRED) && !online()) {
            return skipUnavailable()
        }
        val wait = budget.backoff(problem) ?: return failPlayback(problem.playbackError())
        // 家庭链接每次打开都会重新取址，保留同一次点播的响应版本校验。
        if (problem == Problem.SIGN_EXPIRED && signature.link !is HomeLink) signature = Signature()
        if (focus.waiting) {
            focus.reset()
            queue?.pause()
            wantsPlay = false
        }
        prepare(wait)
    }

    private fun failPlayback(reason: PlaybackError) {
        intent = PlayIntent.FAILED
        checkpoint()
        watched = null
        periodic?.cancel()
        stopAttempt()
        buffering = false
        error = reason
        if (focus.waiting) queue?.pause()
        focus.reset()
        updateMedia()
    }

    private fun invalidate() {
        watched = null
        failPlayback(PlaybackError.CHANGED)
        signature = Signature()
        local = null
        film = null
        queue = null
        round = null
        turn = null
    }

    private fun releaseTransfer() {
        transfer?.let { task ->
            task.cancel()
            owner.launch(NonCancellable + Dispatchers.IO) { task.releasePin() }
        }
        transfer = null
    }

    private fun stopAttempt() {
        checkingCopies = false
        offlineIds = emptyList()
        stopNext()
        input = Any()
        normalVolume = null
        seekable = false
        load?.cancel()
        load = null
        val previous = player
        player = null
        listener = null
        transfer?.cancel()
        previous?.release()
        held?.let { copy -> owner.launch(NonCancellable + Dispatchers.IO) { copy.release() } }
        held = null
        releaseTransfer()
        playing = false
        frame = false
    }

    fun close() {
        checkpoint()
        periodic?.cancel()
        watched = null
        writer = null
        round = null
        expected = null
        foreground.value = false
        focus.reset()
        updateMedia()
        monitor?.cancel()
        monitor = null
        selection = null
        stopAttempt()
        cache.blocked = false
        scheduler?.cancel()
        noticeJob?.cancel()
        notice = null
        local = null
        signature = Signature()
        queue = null
        turn = null
        film = null
    }
}
