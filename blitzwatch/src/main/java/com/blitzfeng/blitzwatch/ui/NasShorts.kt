package com.blitzfeng.blitzwatch.ui

import android.app.Application
import androidx.compose.runtime.*
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.blitz.core.nas.NasFailure
import com.blitz.core.nas.PersonalFailure
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.data.watchStore
import com.blitzfeng.blitzwatch.playback.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okio.ByteString.Companion.encodeUtf8

/** 家庭短视频复用家庭授权和 v1 作品库，始终与 VPS 的同步和离线任务分离。 */
internal class NasShorts(
    app: Application, owner: CoroutineScope, private val connection: () -> HomeConnection,
    preferences: () -> WatchSettings,
) {
    val status get() = connection().status
    private val store = app.watchStore
    private val lastLibrary = stringPreferencesKey("nas_short_library")
    private fun LibraryScope.selection() =
        listOf(site, accountId, libraryId).joinToString("\u0000").encodeUtf8().sha256().hex() + "/" + shortLibraryId

    val library = MediaLibraryRepository(owner, { WatchDatabase.get(app) }, { fail(Problem.UNLOCK) }) {
        preferences().checkOnStart
    }.apply {
        sync = SyncCoordinator(owner, { WatchDatabase.get(app) }, state) { scope, run ->
            connection().withPlaylistSession(scope, run)
        }
        loadShort = { scope, needs -> connection().shortCatalog(scope, needs) }
    }
    val covers = CoverLoader(owner, { CoverStorage.get(app) }) { scope, cover -> connection().shortCover(scope, cover) }
    val playback = PlaybackSession(app, owner, library, { revision, asset -> connection().shortVideo(revision, asset) },
        { app.route() != Route.NONE }, preferences, route = app::route)

    var choices by mutableStateOf<List<String>>(emptyList())
        private set
    var needsLogin by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var attempt by mutableIntStateOf(0)
        private set
    private var requested: String? = null
    private var rescan = false

    fun reset() {
        library.activate(null, false)
        choices = emptyList()
        error = null
        requested = null
        needsLogin = false
        rescan = false
    }

    fun discover(id: String? = null) {
        playback.cancelStartup()
        reset()
        requested = id
        rescan = true
        attempt++
    }

    // 由选中的短视频页持有发现协程。切页时 Compose 取消它，旧结果不能激活新来源。
    suspend fun enter() {
        if (library.state.value.scope != null || choices.isNotEmpty() || error != null) return
        try {
            val api = connection()
            val saved = store.data.first()[lastLibrary]
            val previous = if (!rescan && saved != null)
                api.shortScope(saved.substringAfter('/'))?.takeIf { it.selection() == saved } else null
            if (previous != null) {
                currentCoroutineContext().ensureActive()
                library.activate(previous, saved = false)
                return
            }
            val id = requested ?: run {
                val available = api.shortLibraries()
                currentCoroutineContext().ensureActive()
                if (available.isEmpty()) fail(Problem.EMPTY)
                if (available.size > 1) {
                    choices = available
                    return
                }
                available.single()
            }
            val scope = api.shortScope(id) ?: fail(Problem.UNLOCK)
            store.edit { it[lastLibrary] = scope.selection() }
            currentCoroutineContext().ensureActive()
            library.activate(scope, saved = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            needsLogin = e is PersonalFailure && !e.retryable || e is ConnectionFailure && e.problem in setOf(
                Problem.UNLOCK, Problem.EXPIRED, Problem.ACCOUNT, Problem.DENIED,
            )
            error = when (e) {
                is PersonalFailure -> e.hint
                is NasFailure -> e.reason.hint
                is ConnectionFailure -> e.problem.shortHint
                else -> "读取短视频来源失败，请重试。"
            }
        }
    }
}

internal val Problem.shortHint get() = when (this) {
    Problem.UNLOCK, Problem.EXPIRED, Problem.ACCOUNT -> "请登录个人账号或手动配置家庭 NAS。"
    Problem.EMPTY -> "未找到已发布的短视频。请先用下载器备份到家庭 NAS，再重试。"
    Problem.DENIED -> "请刷新个人账号授权或检查当前账号对 BlitzDownloader 目录的读取权限。"
    else -> hint
}
