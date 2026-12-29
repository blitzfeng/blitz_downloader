package com.blitzfeng.blitzwatch

import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.blitzfeng.blitzwatch.data.Appearance
import com.blitzfeng.blitzwatch.data.PlayCount
import com.blitzfeng.blitzwatch.data.library.VideoOrder
import com.blitzfeng.blitzwatch.data.LayoutMode
import com.blitzfeng.blitzwatch.data.SettingsRepository
import com.blitzfeng.blitzwatch.data.WatchSettings
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsRepositoryTest {
    @get:Rule val folder = TemporaryFolder()

    private fun withStore(test: suspend (DataStore<Preferences>) -> Unit) = runBlocking {
        val job = SupervisorJob()
        try {
            // Windows 的 File.renameTo 无法覆盖已存在的文件，JVM 使用 Okio 执行原子替换。
            val store = PreferenceDataStoreFactory.create(
                storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) {
                    folder.root.resolve("display.preferences_pb").toOkioPath()
                },
                scope = CoroutineScope(job + Dispatchers.IO),
            )
            test(store)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun playbackPreferencesSurviveRestartAndInvalidValues() {
        withStore { store ->
            val repo = SettingsRepository(store)
            assertEquals(3, repo.settings.first().playCount.times)
            assertEquals(true, repo.settings.first().resumePlayback)
            repo.setResumePlayback(false)
            repo.setPlayCount(PlayCount(2))
        }
        withStore { store ->
            val repo = SettingsRepository(store)
            assertEquals(WatchSettings(playCount = PlayCount(2), resumePlayback = false), repo.settings.first())
            repo.setPlayCount(PlayCount.unlimited)
        }
        withStore { store ->
            val repo = SettingsRepository(store)
            assertEquals(PlayCount.unlimited, repo.settings.first().playCount)
            store.edit { it[stringPreferencesKey("play_count")] = "100" }
            assertEquals(WatchSettings(resumePlayback = false), repo.settings.first())
        }
    }

    @Test fun quotaSurvivesLayoutAndRestart() {
        withStore {
            val repo = SettingsRepository(it)
            assertEquals(null, repo.settings.first().offlineQuota)
            repo.setQuota(1073741824L)
            repo.setLayout(LayoutMode.CAR)
        }
        withStore { assertEquals(1073741824L, SettingsRepository(it).settings.first().offlineQuota) }
    }

    @Test fun cacheLimitReopens() {
        withStore { assertEquals("3 GB", SettingsRepository(it).settings.first().cacheLimit.label) }
        for (limit in com.blitzfeng.blitzwatch.playback.CacheLimit.entries) {
            withStore { SettingsRepository(it).setCacheLimit(limit) }
            withStore { assertEquals(limit, SettingsRepository(it).settings.first().cacheLimit) }
        }
    }

    @Test fun autoHideMigratesOldStoreAndSurvivesReopen() {
        withStore { SettingsRepository(it).setSteering(false) }
        withStore {
            val repo = SettingsRepository(it)
            assertEquals(true, repo.settings.first().autoHide)
            repo.setAutoHide(false)
        }
        withStore {
            val repo = SettingsRepository(it)
            assertEquals(WatchSettings(steeringEnabled = false, autoHide = false), repo.settings.first())
            it.edit { prefs -> prefs[stringPreferencesKey("auto_hide_controls")] = "unknown" }
            assertEquals(WatchSettings(steeringEnabled = false), repo.settings.first())
        }
    }

    @Test
    fun startupCheckDefaultsOnAndCanBeDisabledAcrossRestarts() {
        withStore {
            val repo = SettingsRepository(it)
            assertEquals(true, repo.settings.first().checkOnStart)
            repo.setCheckOnStart(false)
        }
        withStore { assertEquals(false, SettingsRepository(it).settings.first().checkOnStart) }
    }

    @Test fun orderAndColdStartAreIndependent() {
        withStore {
            val repo = SettingsRepository(it)
            val initial = repo.settings.first()
            assertEquals(false, initial.shuffle || initial.loop || initial.autoResume)
            assertEquals(true, initial.resumePlayback)
            repo.setShuffle(true)
            repo.setLoop(true)
            repo.setAutoResume(true)
            repo.setResumePlayback(false)
        }
        withStore {
            val repo = SettingsRepository(it)
            assertEquals(WatchSettings(shuffle = true, loop = true, autoResume = true, resumePlayback = false),
                repo.settings.first())
            repo.setShuffle(false)
            assertEquals(true, repo.settings.first().loop)
        }
    }

    @Test
    fun defaultsThenReadBothPreferencesFromDiskAfterReopen() {
        withStore {
            val repository = SettingsRepository(it)
            assertEquals(WatchSettings(), repository.settings.first())
            repository.setAppearance(Appearance.DARK)
            repository.setLayout(LayoutMode.PHONE)
        }
        withStore {
            val repository = SettingsRepository(it)
            assertEquals(WatchSettings(LayoutMode.PHONE, Appearance.DARK), repository.settings.first())
            repository.setAppearance(Appearance.SYSTEM)
            assertEquals(WatchSettings(LayoutMode.PHONE), repository.settings.first())
        }
    }

    @Test
    fun legacyDisplayValuesAndExplicitCarSwitchesSurviveReopen() {
        withStore { store ->
            val repository = SettingsRepository(store)
            repository.setLayout(LayoutMode.CAR)
            repository.setAppearance(Appearance.LIGHT)
            assertEquals(WatchSettings(LayoutMode.CAR, Appearance.LIGHT, null, true), repository.settings.first())
            repository.setStartupPortrait(false)
            repository.setSteering(false)
        }
        withStore {
            val repository = SettingsRepository(it)
            assertEquals(WatchSettings(LayoutMode.CAR, Appearance.LIGHT, false, false), repository.settings.first())
            repository.setStartupPortrait(true)
        }
        withStore {
            assertEquals(WatchSettings(LayoutMode.CAR, Appearance.LIGHT, true, false), SettingsRepository(it).settings.first())
        }
    }

    @Test
    fun unknownValueOnlyResetsTheAffectedField() = withStore { store ->
        val repository = SettingsRepository(store)
        repository.setLayout(LayoutMode.CAR)
        store.edit { it[stringPreferencesKey("appearance")] = "unknown" }
        assertEquals(WatchSettings(LayoutMode.CAR), repository.settings.first())
        repository.setAppearance(Appearance.LIGHT)
        store.edit { it[stringPreferencesKey("layout")] = "unknown" }
        assertEquals(WatchSettings(appearance = Appearance.LIGHT), repository.settings.first())
    }

    @Test fun shortSourceDefaultsToVpsAndPersistsAcrossRestarts() {
        withStore {
            val repo = SettingsRepository(it)
            assertEquals(false, repo.settings.first().homeShorts)
            repo.setHomeShorts(true)
        }
        withStore {
            val repo = SettingsRepository(it)
            assertEquals(true, repo.settings.first().homeShorts)
            repo.setHomeShorts(false)
        }
        withStore { assertEquals(false, SettingsRepository(it).settings.first().homeShorts) }
    }

    @Test fun homeOrderSurvivesColdStartAndUnknownValuesKeepDisplaySettings() {
        withStore {
            SettingsRepository(it).setLayout(LayoutMode.CAR)
            assertEquals(VideoOrder.DOWNLOADED, SettingsRepository(it).settings.first().order)
            SettingsRepository(it).setOrder(VideoOrder.PUBLISHED)
        }
        withStore {
            assertEquals(VideoOrder.PUBLISHED, SettingsRepository(it).settings.first().order)
            SettingsRepository(it).setOrder(VideoOrder.LIKES)
        }
        withStore { store ->
            assertEquals(VideoOrder.LIKES, SettingsRepository(store).settings.first().order)
            store.edit { it[stringPreferencesKey("home_order")] = "unknown" }
        }
        withStore { assertEquals(WatchSettings(LayoutMode.CAR), SettingsRepository(it).settings.first()) }
    }

    @Test
    fun failedWriteKeepsBothValuesAndCanBeRetried() = withStore { store ->
        var fail = true
        val repository = SettingsRepository(object : DataStore<Preferences> by store {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                if (fail) throw IOException("模拟存储不可写")
                return store.updateData(transform)
            }
        })
        SettingsRepository(store).apply {
            setLayout(LayoutMode.CAR)
            setAppearance(Appearance.DARK)
        }
        assertThrows(IOException::class.java) {
            runBlocking { repository.setLayout(LayoutMode.AUTO) }
        }
        assertEquals(WatchSettings(LayoutMode.CAR, Appearance.DARK), repository.settings.first())
        fail = false
        repository.setLayout(LayoutMode.AUTO)
        assertEquals(WatchSettings(appearance = Appearance.DARK), repository.settings.first())
    }
}
