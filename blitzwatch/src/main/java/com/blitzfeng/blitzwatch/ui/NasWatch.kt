package com.blitzfeng.blitzwatch.ui

import android.app.Application
import androidx.compose.runtime.*
import com.blitz.core.nas.NasTransport
import com.blitz.core.nas.PersonalNas
import com.blitzfeng.blitzwatch.data.PlayCount
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.playback.*
import kotlinx.coroutines.*

/** 与原网盘共享数据库和缓存配额，不共享连接、同步任务、正在播放的队列或账号。 */
internal class NasWatch(app: Application, owner: CoroutineScope, private val preferences: () -> WatchSettings) {
    private val transport by lazy { NasTransport.get(app) }
    private val home = lazy { HomeConnection(KeystoreConnectionStore(app, "watch-home"), transport, PersonalNas.get(app)) }
    val connection by home
    val shorts = NasShorts(app, owner, { connection }, preferences)
    val connectionInitialized get() = home.isInitialized()
    private val db = { WatchDatabase.get(app) }
    val library = MediaLibraryRepository(owner, db, { fail(Problem.UNLOCK) }) { true }.apply {
        loadHome = { connection.index(it) }
    }
    val covers = CoverLoader(owner, { CoverStorage.get(app) }) { scope, cover -> connection.cover(scope, cover) }
    var count by mutableStateOf(PlayCount(1))
    var shuffle by mutableStateOf(false)
    var loop by mutableStateOf(false)
    val settings get() = preferences().copy(playCount = count, shuffle = shuffle, loop = loop)
    val playback = PlaybackSession(app, owner, library, { revision, asset -> connection.video(revision, asset) },
        { app.route() != Route.NONE }, { settings }, route = app::route)

    fun identityChanged() {
        if (connectionInitialized) connection.invalidate()
        for (session in listOf(playback, shorts.playback)) {
            session.cancelStartup()
            if (session.active) session.close()
        }
        library.activate(null, saved = false)
        shorts.reset()
    }

    suspend fun enter(source: HomeSource) {
        val saved = connection.scope(source)
        currentCoroutineContext().ensureActive()
        library.activate(saved, saved = true)
    }

    fun leave() {
        if (!playback.active) library.activate(null, saved = false)
    }

    suspend fun rows(revision: HomeRevision): List<HomeRow> {
        library.viewing.flush()
        return withContext(Dispatchers.IO) { db().library().homeRows(revision.localId) }
    }

    suspend fun play(
        state: LibraryState, rows: List<HomeRow>, selected: HomeRow, random: Boolean, resume: Boolean,
    ): Boolean {
        val revision = state.revision ?: return false
        val point = if (resume && selected.resumable)
            db().viewing().point(revision.localId, "home/${selected.videoId}") else null
        val current = library.state.value
        if (playback.active || current.revision != revision || current.loginRequired || current.session != state.session)
            return false
        shuffle = random
        playback.open(Selection(revision, state.session, VideoQuery(), selected.videoId,
            point = point, homeIds = rows.map { it.videoId }))
        return true
    }
}
