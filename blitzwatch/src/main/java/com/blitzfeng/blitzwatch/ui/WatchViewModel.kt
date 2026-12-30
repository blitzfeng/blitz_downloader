package com.blitzfeng.blitzwatch.ui

import android.app.Application
import com.blitzfeng.blitzwatch.playback.Route
import com.blitzfeng.blitzwatch.playback.route
import com.blitzfeng.blitzwatch.playback.PlaybackSession
import com.blitzfeng.blitzwatch.data.PlayCount
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.blitzfeng.blitzwatch.car.OrientationPolicy
import com.blitzfeng.blitzwatch.data.Appearance
import com.blitzfeng.blitzwatch.data.LayoutMode
import com.blitzfeng.blitzwatch.data.SettingsRepository
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.data.watchStore
import com.blitz.core.nas.PersonalNas
import com.blitzfeng.blitzwatch.data.connection.Session
import com.blitzfeng.blitzwatch.data.connection.CloudConnectionRepository
import com.blitzfeng.blitzwatch.data.connection.KeystoreConnectionStore
import com.blitzfeng.blitzwatch.data.library.MediaLibraryRepository
import com.blitzfeng.blitzwatch.data.library.CoverLoader
import com.blitzfeng.blitzwatch.data.library.CoverStorage
import com.blitzfeng.blitzwatch.data.library.WatchDatabase
import com.blitzfeng.blitzwatch.data.library.VideoOrder
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart

internal class WatchViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = SettingsRepository(application.watchStore)
    val storageActions = StorageActions(viewModelScope)
    // 重读须等旧写入及运行时调整都结束，再读取落盘值恢复容量。
    private val preferences = PreferenceState(viewModelScope,
        repository.settings.onStart { storageActions.awaitIdle() }, ::restoreLimits)
    val state = preferences.state
    val orientation = OrientationPolicy()
    private val cloud = CloudConnectionRepository(
        KeystoreConnectionStore(application),
        personalSelection = KeystoreConnectionStore(application, "watch-personal-vps"),
        personalSession = {
            PersonalNas.get(application).current()?.let { id ->
                id.playbackToken?.let { Session(id.vps, id.accountId, it) }
            }
        },
    )
    val covers = CoverLoader(viewModelScope, { CoverStorage.get(application) }, cloud::cover)
    val library = MediaLibraryRepository(viewModelScope, { WatchDatabase.get(application) }, cloud::begin) {
        state.first { it.settings != null }.let { !it.readFailed && it.settings?.checkOnStart == true }
    }
    init {
        library.sync = com.blitzfeng.blitzwatch.data.library.SyncCoordinator(viewModelScope,
            { WatchDatabase.get(application) }, library.state) { scope, run -> run(cloud.playlistSession(scope)) }
    }
    val connection = ConnectionEditor(viewModelScope, cloud) { scope, saved ->
        if (state.value.settings?.homeShorts == false && !state.value.temporary) library.activate(scope, saved)
    }
    private val cache = com.blitzfeng.blitzwatch.playback.PlaybackCache.get(application)
    val offline = com.blitzfeng.blitzwatch.data.library.OfflineRepository(
        viewModelScope, { WatchDatabase.get(application) }, library.state, cache,
        java.io.File(application.noBackupFilesDir, "offline"), { application.route() != Route.NONE }, cloud::video,
        ready = { state.first { it.settings != null && !it.readFailed } })
    val playback = PlaybackSession(application, viewModelScope, library, cloud::video,
        { application.route() != Route.NONE }, {
            val current = state.value
            val settings = current.settings ?: WatchSettings()
            if (current.readFailed) settings.copy(steeringEnabled = false) else settings
        }, route = application::route, copies = offline)

    val nas = NasWatch(application, viewModelScope) { state.value.settings ?: WatchSettings() }

    // 读取成功后需将上限应用到已初始化的离线仓库和播放缓存。
    init {
        preferences.start()
        // 等来源偏好和账号都就绪后再启动 VPS，避免冷启动时短暂加载另一个盘。
        viewModelScope.launch {
            state.mapNotNull { current -> if (current.temporary) null else current.settings?.homeShorts }
                .distinctUntilChanged().collect { home ->
                    if (home) {
                        playback.cancelStartup()
                        library.activate(null, false)
                    } else {
                        nas.shorts.reset()
                        val saved = connection.state.value.saved
                        if (saved != library.state.value.scope) library.activate(saved, false)
                    }
                }
        }
    }

    override fun onCleared() {
        playback.close()
        nas.playback.close()
        nas.shorts.playback.close()
    }

    private suspend fun restoreLimits(settings: WatchSettings) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            offline.adjustQuota(settings.offlineQuota ?: com.blitzfeng.blitzwatch.playback.quota(cache.carDevice))
            runCatching { playback.cache.adjust(settings.cacheLimit.bytes) }
        }
    }

    suspend fun persistQuota(bytes: Long) {
        if (!state.value.writable) throw java.io.IOException()
        repository.setQuota(bytes)
        offline.adjustQuota(bytes)
    }

    suspend fun persistLimit(limit: com.blitzfeng.blitzwatch.playback.CacheLimit) {
        if (!state.value.writable) throw java.io.IOException()
        repository.setCacheLimit(limit)
    }

    fun retryRead() = preferences.retryRead()

    fun selectShorts(home: Boolean) = preferences.save(Preference.SHORTS) {
        playback.cancelStartup()
        nas.shorts.playback.cancelStartup()
        repository.setHomeShorts(home)
    }

    fun selectOrder(order: VideoOrder) = preferences.save(Preference.ORDER) { repository.setOrder(order) }
    fun setPlayCount(count: PlayCount) = preferences.save(Preference.COUNT) { repository.setPlayCount(count) }
    fun setShuffle(enabled: Boolean) = preferences.save(Preference.SHUFFLE) { repository.setShuffle(enabled) }
    fun setLoop(enabled: Boolean) = preferences.save(Preference.LOOP) { repository.setLoop(enabled) }
    fun setAutoResume(enabled: Boolean) = preferences.save(Preference.AUTO_RESUME) { repository.setAutoResume(enabled) }
    fun setAutoHide(enabled: Boolean) = preferences.save(Preference.HIDE) { repository.setAutoHide(enabled) }
    fun setResumePlayback(enabled: Boolean) = preferences.save(Preference.RESUME) { repository.setResumePlayback(enabled) }
    fun selectLayout(mode: LayoutMode) = preferences.save(Preference.LAYOUT) { repository.setLayout(mode) }
    fun selectAppearance(mode: Appearance) = preferences.save(Preference.THEME) { repository.setAppearance(mode) }
    fun setPortrait(enabled: Boolean) = preferences.save(Preference.PORTRAIT) { repository.setStartupPortrait(enabled) }
    fun setSteering(enabled: Boolean) = preferences.save(Preference.STEERING) { repository.setSteering(enabled) }
    fun setCheckOnStart(enabled: Boolean) = preferences.save(Preference.CHECK) { repository.setCheckOnStart(enabled) }

}
