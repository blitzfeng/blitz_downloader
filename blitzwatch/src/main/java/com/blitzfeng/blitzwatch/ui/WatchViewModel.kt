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
import com.blitzfeng.blitzwatch.data.connection.CloudConnectionRepository
import com.blitzfeng.blitzwatch.data.connection.KeystoreConnectionStore
import com.blitzfeng.blitzwatch.data.library.MediaLibraryRepository
import com.blitzfeng.blitzwatch.data.library.CoverLoader
import com.blitzfeng.blitzwatch.data.library.CoverStorage
import com.blitzfeng.blitzwatch.data.library.WatchDatabase
import com.blitzfeng.blitzwatch.data.library.VideoOrder
import kotlinx.coroutines.flow.first
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

internal data class WatchState(
    val settings: WatchSettings? = null,
    val readFailed: Boolean = false,
    val writeFailed: Boolean = false,
)

internal class WatchViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = SettingsRepository(application.watchStore)
    private val current = MutableStateFlow(WatchState())
    val state = current.asStateFlow()
    val orientation = OrientationPolicy()
    private val cloud = CloudConnectionRepository(KeystoreConnectionStore(application))
    val covers = CoverLoader(viewModelScope, { CoverStorage.get(application) }, cloud::cover)
    val library = MediaLibraryRepository(viewModelScope, { WatchDatabase.get(application) }, cloud::begin) {
        state.first { it.settings != null }.let { !it.readFailed && it.settings?.checkOnStart == true }
    }
    init {
        library.sync = com.blitzfeng.blitzwatch.data.library.SyncCoordinator(viewModelScope,
            { WatchDatabase.get(application) }, library.state, cloud::playlistSession)
    }
    val connection = ConnectionEditor(viewModelScope, cloud, library::activate)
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

    override fun onCleared() = playback.close()

    private var observation: Job = observeSettings()

    suspend fun persistQuota(bytes: Long) {
        repository.setQuota(bytes)
        offline.adjustQuota(bytes)
    }

    suspend fun persistLimit(limit: com.blitzfeng.blitzwatch.playback.CacheLimit) = repository.setCacheLimit(limit)

    private fun observeSettings() = viewModelScope.launch {
        repository.settings.catch { error ->
            if (error !is IOException) throw error
            current.value = WatchState(current.value.settings ?: WatchSettings(), readFailed = true)
        }.collect {
            if (current.value.settings == null || current.value.readFailed) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    offline.adjustQuota(it.offlineQuota ?: com.blitzfeng.blitzwatch.playback.quota(cache.carDevice))
                    runCatching { playback.cache.adjust(it.cacheLimit.bytes) }
                }
            }
            current.value = WatchState(it)
        }
    }

    fun retryRead() {
        if (current.value.readFailed && !observation.isActive) observation = observeSettings()
    }

    fun selectOrder(order: VideoOrder) = save { repository.setOrder(order) }
    fun setPlayCount(count: PlayCount) = save { repository.setPlayCount(count) }
    fun setShuffle(enabled: Boolean) = save { repository.setShuffle(enabled) }
    fun setLoop(enabled: Boolean) = save { repository.setLoop(enabled) }
    fun setAutoResume(enabled: Boolean) = save { repository.setAutoResume(enabled) }
    fun setAutoHide(enabled: Boolean) = save { repository.setAutoHide(enabled) }
    fun setResumePlayback(enabled: Boolean) = save { repository.setResumePlayback(enabled) }
    fun selectLayout(mode: LayoutMode) = save { repository.setLayout(mode) }
    fun selectAppearance(mode: Appearance) = save { repository.setAppearance(mode) }
    fun setPortrait(enabled: Boolean) = save { repository.setStartupPortrait(enabled) }
    fun setSteering(enabled: Boolean) = save { repository.setSteering(enabled) }
    fun setCheckOnStart(enabled: Boolean) = save { repository.setCheckOnStart(enabled) }

    private fun save(write: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                write()
                current.value = current.value.copy(writeFailed = false)
            } catch (_: IOException) {
                current.value = current.value.copy(writeFailed = true)
            }
        }
    }
}
