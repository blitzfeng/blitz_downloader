package com.blitzfeng.blitzwatch.data

import android.content.Context
import com.blitzfeng.blitzwatch.playback.CacheLimit
import com.blitzfeng.blitzwatch.data.library.VideoOrder
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal val Context.watchStore by preferencesDataStore(name = "display")

internal enum class LayoutMode { AUTO, CAR, PHONE }
internal enum class Appearance { SYSTEM, DARK, LIGHT }

internal data class PlayCount(val times: Int? = 3) {
    init { require(times == null || times in 1..99) }

    val label get() = times?.let { "$it 遍" } ?: "无限"

    companion object {
        val unlimited = PlayCount(null)
        fun custom(value: String): PlayCount? =
            value.takeIf { it.length in 1..2 && it.all { c -> c in '0'..'9' } }
                ?.toIntOrNull()?.takeIf { it in 1..99 }?.let(::PlayCount)
    }
}

internal data class WatchSettings(
    val layout: LayoutMode = LayoutMode.AUTO,
    val appearance: Appearance = Appearance.SYSTEM,
    // 未选择时按设备判断，不能把手机上的布局预览当成车机。
    val startupPortrait: Boolean? = null,
    val steeringEnabled: Boolean = true,
    val checkOnStart: Boolean = true,
    val order: VideoOrder = VideoOrder.DOWNLOADED,
    val playCount: PlayCount = PlayCount(),
    val resumePlayback: Boolean = true,
    val autoHide: Boolean = true,
    val shuffle: Boolean = false,
    val loop: Boolean = false,
    val autoResume: Boolean = false,
    val offlineQuota: Long? = null,
    val cacheLimit: CacheLimit = CacheLimit.THREE,
    val homeShorts: Boolean = false,
)

/** 只观察已落盘的偏好。写入使用单键事务，失败交给界面提示，保留上次确认的选择。 */
internal class SettingsRepository(private val store: DataStore<Preferences>) {
    private val shortKey = booleanPreferencesKey("home_shorts")
    private val layoutKey = stringPreferencesKey("layout")
    private val appearanceKey = stringPreferencesKey("appearance")
    private val portraitKey = booleanPreferencesKey("startup_portrait")
    private val steeringKey = booleanPreferencesKey("steering_enabled")
    private val checkKey = booleanPreferencesKey("check_library_on_start")

    private val orderKey = stringPreferencesKey("home_order")
    private val countKey = stringPreferencesKey("play_count")
    private val hideKey = booleanPreferencesKey("auto_hide_controls")
    private val resumeKey = booleanPreferencesKey("resume_playback")
    private val shuffleKey = booleanPreferencesKey("shuffle")
    private val loopKey = booleanPreferencesKey("loop")
    private val autoResumeKey = booleanPreferencesKey("auto_resume")
    private val quotaKey = androidx.datastore.preferences.core.longPreferencesKey("offline_quota_bytes")
    private val cacheKey = stringPreferencesKey("video_cache_limit")

    val settings: Flow<WatchSettings> = store.data.map { values ->
        WatchSettings(
            homeShorts = values[shortKey] ?: false,
            layout = LayoutMode.entries.find { it.name == values[layoutKey] } ?: LayoutMode.AUTO,
            appearance = Appearance.entries.find { it.name == values[appearanceKey] } ?: Appearance.SYSTEM,
            startupPortrait = values[portraitKey],
            steeringEnabled = values[steeringKey] ?: true,
            checkOnStart = values[checkKey] ?: true,
            order = VideoOrder.entries.find { it.name == values[orderKey] } ?: VideoOrder.DOWNLOADED,
            playCount = when (val raw = values.asMap()[countKey] as? String) {
                "unlimited" -> PlayCount.unlimited
                else -> PlayCount.custom(raw.orEmpty()) ?: PlayCount()
            },
            autoHide = values.asMap()[hideKey] as? Boolean ?: true,
            resumePlayback = values.asMap()[resumeKey] as? Boolean ?: true,
            shuffle = values.asMap()[shuffleKey] as? Boolean ?: false,
            loop = values.asMap()[loopKey] as? Boolean ?: false,
            autoResume = values.asMap()[autoResumeKey] as? Boolean ?: false,
            offlineQuota = (values.asMap()[quotaKey] as? Long)?.takeIf { it > 0 },
            cacheLimit = CacheLimit.entries.find { it.name == values.asMap()[cacheKey] } ?: CacheLimit.THREE,
        )
    }.distinctUntilChanged()

    suspend fun setHomeShorts(home: Boolean) { store.edit { it[shortKey] = home } }

    suspend fun setQuota(bytes: Long) {
        require(bytes > 0)
        store.edit { it[quotaKey] = bytes }
    }

    suspend fun setCacheLimit(limit: CacheLimit) { store.edit { it[cacheKey] = limit.name } }

    suspend fun setPlayCount(count: PlayCount) {
        store.edit { it[countKey] = count.times?.toString() ?: "unlimited" }
    }

    suspend fun setShuffle(enabled: Boolean) { store.edit { it[shuffleKey] = enabled } }
    suspend fun setLoop(enabled: Boolean) { store.edit { it[loopKey] = enabled } }
    suspend fun setAutoResume(enabled: Boolean) { store.edit { it[autoResumeKey] = enabled } }

    suspend fun setAutoHide(enabled: Boolean) {
        store.edit { it[hideKey] = enabled }
    }

    suspend fun setResumePlayback(enabled: Boolean) {
        store.edit { it[resumeKey] = enabled }
    }

    suspend fun setOrder(order: VideoOrder) {
        store.edit { it[orderKey] = order.name }
    }

    suspend fun setLayout(mode: LayoutMode) {
        store.edit { it[layoutKey] = mode.name }
    }

    suspend fun setAppearance(mode: Appearance) {
        store.edit { it[appearanceKey] = mode.name }
    }

    suspend fun setStartupPortrait(enabled: Boolean) {
        store.edit { it[portraitKey] = enabled }
    }

    suspend fun setSteering(enabled: Boolean) {
        store.edit { it[steeringKey] = enabled }
    }

    suspend fun setCheckOnStart(enabled: Boolean) {
        store.edit { it[checkKey] = enabled }
    }
}
