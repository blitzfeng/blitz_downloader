package com.blitzfeng.blitzwatch.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal val Context.watchStore by preferencesDataStore(name = "display")

internal enum class LayoutMode { AUTO, CAR, PHONE }
internal enum class Appearance { SYSTEM, DARK, LIGHT }

internal data class WatchSettings(
    val layout: LayoutMode = LayoutMode.AUTO,
    val appearance: Appearance = Appearance.SYSTEM,
)

/** 只观察已落盘的偏好。写入使用单键事务，失败交给界面提示，保留上次确认的选择。 */
internal class SettingsRepository(private val store: DataStore<Preferences>) {
    private val layoutKey = stringPreferencesKey("layout")
    private val appearanceKey = stringPreferencesKey("appearance")

    val settings: Flow<WatchSettings> = store.data.map { values ->
        WatchSettings(
            layout = LayoutMode.entries.find { it.name == values[layoutKey] } ?: LayoutMode.AUTO,
            appearance = Appearance.entries.find { it.name == values[appearanceKey] } ?: Appearance.SYSTEM,
        )
    }.distinctUntilChanged()

    suspend fun setLayout(mode: LayoutMode) {
        store.edit { it[layoutKey] = mode.name }
    }

    suspend fun setAppearance(mode: Appearance) {
        store.edit { it[appearanceKey] = mode.name }
    }
}
