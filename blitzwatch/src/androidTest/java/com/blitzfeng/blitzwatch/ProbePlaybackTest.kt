package com.blitzfeng.blitzwatch

import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController as SessionController
import androidx.test.filters.SdkSuppress
import com.blitzfeng.blitzwatch.playback.HISTORY_LIMIT
import com.blitzfeng.blitzwatch.playback.ProbeScreen
import com.blitzfeng.blitzwatch.playback.ProbeViewModel
import com.blitzfeng.blitzwatch.playback.Step
import com.blitzfeng.blitzwatch.ui.WatchTheme
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ProbePlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private lateinit var probe: ProbeViewModel
    private lateinit var platform: MediaController

    private fun <T> ui(block: ProbeViewModel.() -> T): T = compose.runOnUiThread { probe.block() }

    private fun awaitState(block: ProbeViewModel.() -> Boolean) {
        compose.waitUntil(15_000) { ui(block) }
    }

    private fun screenOn() = (compose.activity.window.decorView as ViewGroup)
        .descendants.filterIsInstance<SurfaceView>().single().keepScreenOn

    @Before
    fun start() {
        compose.runOnUiThread {
            probe = ProbeViewModel(compose.activity.application)
            compose.activity.setContent {
                WatchTheme(false) { ProbeScreen(true, onBack = {}, model = probe) }
            }
        }
        awaitState { frame && playing && player.currentPosition > 100 && compose.activity.mediaController != null }
        platform = ui {
            assertTrue(screenOn())
            compose.activity.mediaController!!
        }
        awaitState { platform.playbackState?.state == PlaybackState.STATE_PLAYING }
    }

    @After
    fun close() {
        if (::probe.isInitialized) ui { closePlayback() }
    }

    private fun key(code: Int, downTime: Long = SystemClock.uptimeMillis(), repeats: Int = 0) {
        for (count in 0..repeats) {
            platform.dispatchMediaButtonEvent(KeyEvent(downTime, downTime + count, KeyEvent.ACTION_DOWN, code, count))
        }
        platform.dispatchMediaButtonEvent(KeyEvent(downTime, downTime + repeats + 1, KeyEvent.ACTION_UP, code, 0))
    }

    private fun assertStable(index: Int) {
        SystemClock.sleep(350)
        ui { assertEquals(index, player.currentMediaItemIndex) }
    }

    @Test
    fun rawButtonRepeatsAndRapidPressesUseOnlyOneCommandPerCycle() {
        ui { clearHistory() }
        val time = SystemClock.uptimeMillis()
        key(KeyEvent.KEYCODE_MEDIA_NEXT, time, 3)
        awaitState { index == 1 && playing }
        assertStable(1)
        key(KeyEvent.KEYCODE_MEDIA_NEXT, time + 5)
        key(KeyEvent.KEYCODE_MEDIA_NEXT, time + 6)
        awaitState { index == 0 }
        assertStable(0)
        ui {
            assertEquals(3, history.count { "队列" in it })
            assertEquals(3, history.count { "会话命令" in it })
            assertTrue(history.any { "会话按键" in it && "重复 3" in it })
            toggle()
        }
        key(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        awaitState { index == 2 && frame }
        awaitState {
            platform.playbackState?.state == PlaybackState.STATE_PAUSED &&
                platform.playbackState?.activeQueueItemId == 2L
        }
        ui {
            assertFalse(player.playWhenReady)
            assertFalse(screenOn())
            assertEquals(0L, player.currentPosition)
            assertEquals("sample-3", player.currentMediaItem?.mediaId)
        }
    }

    @Test
    fun controllerWithoutKeySkipsFromSecondHalfAndCannotReplaceQueue() {
        val future = ui {
            clearHistory()
            SessionController.Builder(compose.activity, session!!.token).buildAsync()
        }
        val controller = future.get(10, TimeUnit.SECONDS)
        try {
            ui {
                assertFalse(controller.isCommandAvailable(Player.COMMAND_SET_MEDIA_ITEM))
                assertFalse(controller.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS))
                assertFalse(controller.isCommandAvailable(Player.COMMAND_SEEK_TO_MEDIA_ITEM))
                controller.setMediaItem(MediaItem.Builder().setMediaId("other").build())
                controller.seekToNextMediaItem()
            }
            awaitState { index == 1 && playing && player.currentPosition in 1650..2350 }
            ui { controller.seekToPrevious() }
            awaitState { index == 0 && playing }
            ui {
                assertTrue(player.currentPosition < 1000)
                assertEquals(3, player.mediaItemCount)
                assertEquals("sample-1", player.currentMediaItem?.mediaId)
                assertTrue(history.any { "会话命令 · 上一条" in it })
                assertFalse(history.any { "按键" in it || "窗口" in it })
                toggle()
                controller.seekToPreviousMediaItem()
            }
            awaitState { index == 2 && frame }
            awaitState { !controller.isPlaying && controller.currentMediaItemIndex == 2 }
            ui {
                assertEquals(0L, player.currentPosition)
                assertFalse(player.playWhenReady)
                controller.seekToNext()
            }
            awaitState { index == 0 }
            ui { assertFalse(player.playWhenReady) }
        } finally {
            ui { controller.release() }
        }
    }

    @Test
    fun foregroundOnlyAndManualPauseSurvivesBackground() {
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        ui {
            assertFalse(playing)
            assertNull(session)
            assertFalse(foreground)
        }
        platform.transportControls.skipToNext()
        key(KeyEvent.KEYCODE_MEDIA_NEXT)
        assertStable(0)
        scenario.moveToState(Lifecycle.State.RESUMED)
        awaitState { playing && session != null }
        ui {
            toggle()
            screenStep(Step.NEXT)
            assertEquals(0L, player.currentPosition)
        }
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        awaitState { foreground && frame }
        ui {
            assertEquals(1, index)
            assertFalse(player.playWhenReady)
            assertFalse(playing)
        }
    }

    @Test
    fun closedDisabledAndEmptySessionsRejectStaleCommands() {
        ui { setSteering(false); assertNull(session) }
        platform.transportControls.skipToNext()
        key(KeyEvent.KEYCODE_MEDIA_NEXT)
        assertStable(0)
        ui {
            screenStep(Step.NEXT)
            assertEquals(1, index)
            setSteering(true)
            assertNotNull(session)
        }
        compose.waitForIdle()
        val second = ui { compose.activity.mediaController!! }
        ui { player.clearMediaItems(); assertNull(session) }
        second.transportControls.skipToPrevious()
        assertStable(0)
        ui {
            assertEquals(0, player.mediaItemCount)
            closePlayback()
            assertTrue(released)
            assertNull(session)
            assertTrue(history.isEmpty())
        }
        second.transportControls.skipToNext()
        SystemClock.sleep(300)
        ui { assertTrue(history.isEmpty()) }
    }

    @Test
    @SdkSuppress(minSdkVersion = 26)
    fun competingAudioFocusPausesAndStopsExternalControl() {
        val manager = compose.activity.getSystemService(AudioManager::class.java)
        val other = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setOnAudioFocusChangeListener { }.build()
        try {
            assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, manager.requestAudioFocus(other))
            awaitState { !playing && session == null }
            platform.transportControls.skipToNext()
            key(KeyEvent.KEYCODE_MEDIA_NEXT)
            assertStable(0)
        } finally {
            manager.abandonAudioFocusRequest(other)
        }
        ui { assertFalse(player.playWhenReady); toggle() }
        awaitState { playing && session != null }
    }

    @Test
    fun preparingAndErrorsNeverReportFalseSuccess() {
        ui {
            screenStep(Step.NEXT)
            assertTrue(player.playWhenReady)
            leave()
            enter()
            assertTrue(player.playWhenReady)
        }
        awaitState { frame && playing && index == 1 }
        ui {
            player.setMediaItem(MediaItem.fromUri("asset:///missing-test-file.mp4"))
            player.prepare()
        }
        awaitState { failed }
        ui {
            assertFalse(playing)
            assertFalse(screenOn())
            assertFalse(frame)
            assertNull(session)
            assertFalse(history.any { "missing" in it || "://" in it })
            toggle()
        }
        awaitState { failed && history.any { "重试" in it } }
    }

    @Test
    fun windowOnlyObservesTargetKeysAndHistoryIsEphemeral() {
        ui {
            clearHistory()
            observeKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP), true)
            observeKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOICE_ASSIST), true)
            assertTrue(history.isEmpty())
            repeat(HISTORY_LIMIT + 2) {
                observeKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT), true)
            }
            assertEquals(HISTORY_LIMIT, history.size)
            assertTrue(history.all { "窗口" in it && "87" in it })
            assertEquals(0, index)
            clearHistory()
            assertTrue(history.isEmpty())
        }
        key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        assertStable(0)
        ui { assertFalse(history.any { "85" in it.substringAfter("ms") }) }
    }
}
