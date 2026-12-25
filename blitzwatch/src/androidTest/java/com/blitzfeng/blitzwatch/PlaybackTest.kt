package com.blitzfeng.blitzwatch

import android.graphics.Bitmap
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.TextureView
import android.view.ViewGroup
import androidx.core.view.descendants
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import com.blitzfeng.blitzwatch.playback.requestPlaybackFocus
import java.util.concurrent.TimeUnit
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackException
import com.blitzfeng.blitzwatch.data.connection.Problem
import com.blitzfeng.blitzwatch.data.connection.StreamFailure
import com.blitzfeng.blitzwatch.data.library.VideoQuery
import com.blitzfeng.blitzwatch.playback.Selection
import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.*
import com.blitzfeng.blitzwatch.data.connection.LibraryRequest
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.playback.PlaybackError
import com.blitzfeng.blitzwatch.playback.PlaybackSession
import com.blitzfeng.blitzwatch.ui.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

@OptIn(ExperimentalTestApi::class)
internal class PlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val fixture = LibraryFixture()
    private val site = PlaybackSite()
    private var size by mutableStateOf(DpSize(360.dp, 800.dp))
    private var settings by mutableStateOf(WatchSettings())
    private var online = true
    private var dark by mutableStateOf(true)
    private var carOverride by mutableStateOf(false)
    private var fakeFocus = false
    private lateinit var signal: (Int) -> Unit
    private lateinit var session: PlaybackSession
    private lateinit var repository: MediaLibraryRepository

    private fun sample(sequence: Int = 1) = Sample(12, sequence, filterDemo = true,
        tagName = if (sequence == 1) "自然" else "山野", cover = false, title = "山海来信 · ", movie = site.digest)

    @After fun close() {
        if (::session.isInitialized) compose.runOnUiThread { session.close() }
        fixture.close()
        site.close()
    }

    private fun render() {
        runBlocking { fixture.apply(sample(), site.scope) }
        compose.runOnUiThread {
            val owner = compose.activity.lifecycleScope
            repository = MediaLibraryRepository(owner, { fixture.db }, {
                LibraryRequest(site.scope, sample(2).decode(), { error("合成库") }) { it() }
            }) { false }
            val connection = ConnectionEditor(owner, site.cloud, repository::activate)
            session = PlaybackSession(compose.activity.application, owner, repository, site.cloud::video,
                { online }, { settings }) { changed ->
                if (fakeFocus) {
                    signal = changed
                    ({})
                } else compose.activity.application.requestPlaybackFocus(changed)
            }
            compose.activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size) then
                    DeviceConfigurationOverride.FontScale(if (size.width == 320.dp) 1.6f else 1f)) {
                    WatchTheme(dark) {
                        val frame = if (size.width == 360.dp) Modifier.systemBarsPadding() else Modifier
                        Surface(frame.fillMaxSize()) {
                            WatchNavigation(WatchState(settings), DisplayMode(carOverride || size.width >= 600.dp, dark),
                                {}, {}, false, {}, {}, {}, connection = connection, library = repository,
                                playback = session, onCount = { settings = settings.copy(playCount = it) },
                                onAutoHide = { settings = settings.copy(autoHide = it) },
                                onResumePlayback = { settings = settings.copy(resumePlayback = it) })
                        }
                    }
                }
            }
        }
        waitFor(hasTestTag("home-grid"))
    }

    private fun waitFor(match: SemanticsMatcher) = compose.waitUntilExactlyOneExists(match, 15_000)
    private fun click(label: String) = compose.onNode(hasText(label) and hasClickAction()).performClick()
    private fun control(label: String) = compose.onNodeWithContentDescription(label)
    private fun <T> ui(block: PlaybackSession.() -> T) = compose.runOnUiThread { session.block() }
    private fun await(condition: PlaybackSession.() -> Boolean) {
        compose.waitUntil(15_000) { ui(condition) }
    }
    private fun frame(id: String, pass: Long = 1) {
        await { error != null || (frame && playing && turn?.id == id && turn?.pass == pass) }
        assertNull(ui { error })
    }

    private fun capture(name: String, sheet: Boolean = false) {
        if (InstrumentationRegistry.getArguments().getString("p31Screens") != "true") return
        compose.waitForIdle()
        val image = if (sheet) InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            else compose.onNodeWithTag("playback").captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "p31-$name.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun filtered(index: Int = 7) {
        render()
        click("作者")
        val author = hasAnyAncestor(hasTestTag("filter-panel")) and hasText("远山") and hasClickAction()
        waitFor(author)
        compose.onNode(author).performClick()
        waitFor(hasTestTag("result-count") and hasText("3"))
        if (size.width >= 600.dp) control("收起").performClick()
        waitFor(hasText("山海来信 · $index"))
        click("山海来信 · $index")
    }

    @Test fun filteredNaturalPlaybackControlsAndReturn() {
        // 下载时间降序对应 11、3、7，直接点播第二项。
        filtered(3)
        frame("03")
        val engine = ui { player }
        val requests = site.paths.size
        assertEquals(1, requests)
        assertTrue(site.paths.last().endsWith("-3.mp4"))
        capture("phone")
        frame("03", 2)
        frame("03", 3)
        assertSame(engine, ui { player })
        assertEquals(requests, site.paths.size)
        assertTrue(site.offsets.any { it > 0 })
        frame("07")
        ui { settings = settings.copy(playCount = PlayCount(1)) }
        await { ended && !playing }
        control("下一条").assertIsNotEnabled()
        control("重新播放").performClick()
        frame("07")
        control("返回首页").performClick()
        waitFor(hasTestTag("result-count") and hasText("3"))
        waitFor(hasContentDescription("刚刚播放"))
        assertNull(ui { player })
        assertFalse(ui { active })
    }

    @Test fun carAndPhoneCountEditorAndManualChanges() {
        size = DpSize(720.dp, 1100.dp)
        filtered()
        frame("07")
        capture("car")
        control("暂停").performClick()
        val original = ui { player }
        control("每条播放次数，3 遍").performClick()
        waitFor(hasText("3 遍"))
        compose.onNodeWithText("3 遍").assertIsSelected()
        click("无限")
        click("确定")
        waitFor(hasContentDescription("每条播放次数，无限"))
        assertSame(original, ui { player })
        control("上一条").performClick()
        await { turn?.id == "03" && frame && !playing }
        assertFalse(ui { wantsPlay })
        control("上一条").performClick()
        await { turn?.id == "011" && frame && !playing }
        control("上一条").assertIsNotEnabled()
        control("下一条").performClick()
        await { turn?.id == "03" && frame && !playing }
        ui { size = DpSize(1024.dp, 600.dp) }
        control("播放").performClick()
        await { playing }
        capture("landscape")
        control("暂停").performClick()
        ui { size = DpSize(320.dp, 640.dp) }
        control("播放").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        capture("narrow")
        control("每条播放次数，无限").performClick()
        waitFor(hasTestTag("play-count-input"))
        val input = compose.onNodeWithTag("play-count-input")
        input.performScrollTo().performClick().performTextReplacement("100")
        compose.onNodeWithText("确定").assertIsNotEnabled()
        input.performTextReplacement("2")
        Thread.sleep(800)
        compose.onNodeWithText("确定").assertIsDisplayed().assertIsEnabled()
        capture("input", true)
        input.performImeAction()
        click("确定")
        waitFor(hasContentDescription("每条播放次数，2 遍"))
        ui { size = DpSize(360.dp, 800.dp) }
        control("返回首页").performClick()
        control("设置").performClick()
        compose.onNodeWithText("每条播放次数").performScrollTo().performClick()
        waitFor(hasTestTag("play-count-input"))
        compose.onNodeWithTag("play-count-input").assertTextContains("2")
        click("5 遍")
        click("确定")
        compose.onNodeWithText("返回前台恢复播放").performScrollTo().performClick()
        assertFalse(settings.resumePlayback)
        assertEquals(5, settings.playCount.times)
    }

    @Test fun foregroundAndPausedReturns() {
        filtered()
        frame("07")
        await { position > 150 }
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        val saved = ui { position }
        assertFalse(ui { playing })
        scenario.moveToState(Lifecycle.State.RESUMED)
        await { playing && position >= saved }
        control("暂停").performClick()
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        assertFalse(ui { wantsPlay || playing })
        control("播放").performClick()
        ui { settings = settings.copy(resumePlayback = false) }
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        assertFalse(ui { wantsPlay || playing })
    }

    @Test fun expiryRetriesAndDisconnectedManualRecovery() {
        site.failures = listOf(403, 503, 503)
        filtered()
        await { error != null }
        assertEquals(PlaybackError.NETWORK, ui { error })
        assertEquals(2, site.paths.size)
        assertEquals(3, site.offsets.size)
        assertEquals(1L, ui { turn?.pass })
        ui { online = false }
        click("重试")
        await { error == PlaybackError.OFFLINE }
        assertEquals(2, site.paths.size)
        site.failures = site.failures + 403
        ui { online = true }
        click("重试")
        frame("07")
        assertEquals(4, site.paths.size)
        assertEquals(1L, ui { turn?.pass })
        assertFalse(site.leaked)
    }

    @Test fun staleLoadsAndTagOnlyRefresh() {
        site.delayMs = 1100
        filtered()
        await { site.paths.isNotEmpty() }
        ui { repository.refresh() }
        await { repository.state.value.revision?.sequence == 2L }
        frame("07")
        await { film?.tags?.contains("山野") == true }
        assertEquals(1, site.paths.size)
        control("上一条").performClick()
        await { site.paths.size >= 2 }
        control("返回首页").performClick()
        waitFor(hasTestTag("home-grid"))
        Thread.sleep(1400)
        assertFalse(ui { active || playing })
        assertNull(ui { player })
    }

    @Test fun loginExpiryAndSkipWhenAvailable() {
        site.loginExpired = true
        filtered(3)
        waitFor(hasText(PlaybackError.LOGIN.message))
        assertTrue(site.offsets.isEmpty())
        site.loginExpired = false
        capture("failure")
        click("跳过")
        frame("07")
        site.loginExpired = true
        control("上一条").performClick()
        waitFor(hasText(PlaybackError.LOGIN.message))
        click("重新登录")
        waitFor(hasText("OpenList · 重新登录"))
        assertFalse(ui { active })
        assertNull(ui { player })
    }

    @Test fun nonzeroSecondPassFailureAndBackgroundDuringBackoff() {
        filtered(3)
        frame("03", 2)
        await { position in 300..2000 }
        val failure = PlaybackException(null, StreamFailure(Problem.SIGN_EXPIRED),
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        val old = ui {
            toggle()
            val previous = player!! to turn!!
            playerFailed(previous.first, previous.second, failure)
            leave()
            previous
        }
        val positionMs = ui { position }
        assertTrue(positionMs > 0)
        Thread.sleep(850)
        assertNull(ui { player })
        assertEquals(1, site.paths.size)
        ui { enter() }
        await { frame && !playing && player != null }
        assertEquals(2, site.paths.size)
        assertSame(old.second, ui { turn })
        assertTrue(ui { player!!.currentPosition >= positionMs - 50 })
        ui { playerFailed(old.first, old.second, failure) }
        assertNull(ui { error })
        assertNotNull(ui { player })
        ui {
            playerFailed(player!!, turn!!, PlaybackException(null, StreamFailure(Problem.NETWORK),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
            close()
        }
        val reads = site.offsets.size
        Thread.sleep(1200)
        assertEquals(reads, site.offsets.size)
        assertNull(ui { player })
    }

    @Test fun queueLoadReplacementBackgroundAndScopeChange() {
        render()
        ui {
            val state = repository.state.value
            fun request(id: String) = Selection(state.revision!!, state.session, VideoQuery(), id)
            open(request("03"))
            enter()
            leave()
            close()
            open(request("07"))
            open(request("011"))
            enter()
            leave()
        }
        await { turn?.id == "011" }
        assertTrue(site.paths.isEmpty())
        assertNull(ui { player })
        ui { enter() }
        await { player != null }
        assertEquals(1, site.paths.size)
        ui { repository.activate(null, false) }
        await { error == PlaybackError.CHANGED && player == null }
        assertFalse(ui { playing })
    }

    private val canvas get() = compose.onNodeWithTag("playback-canvas")
    private val bar get() = compose.onNodeWithTag("seek-bar")
    private fun screenOn() = (compose.activity.window.decorView as ViewGroup)
        .descendants.filterIsInstance<TextureView>().single().keepScreenOn

    private fun screen(name: String, settingsPage: Boolean = false) {
        if (InstrumentationRegistry.getArguments().getString("p32Screens") != "true") return
        compose.waitForIdle()
        val node = if (settingsPage) compose.onRoot() else compose.onNodeWithTag("playback")
        File(compose.activity.cacheDir, "p32-$name.png").outputStream().use {
            check(node.captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun modeGeometryThemeAndPreference() {
        filtered(3)
        frame("03")
        await { screenOn() }
        screen("phone-dark")
        control("暂停").performClick()
        await { !playing && !screenOn() }
        val original = ui { Triple(player, turn, player!!.currentPosition) }
        val requests = site.paths.size
        click("完整")
        screen("phone-fill")
        click("填充")
        assertEquals(original, ui { Triple(player, turn, player!!.currentPosition) })
        assertEquals(requests, site.paths.size)
        for ((width, height) in listOf(360 to 800, 720 to 1100, 1024 to 600, 320 to 640)) {
            for (night in listOf(true, false)) {
                ui {
                    size = DpSize(width.dp, height.dp)
                    carOverride = width == 320
                    dark = night
                }
                control("返回首页").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                control("每条播放次数，3 遍").assertIsDisplayed().assertWidthIsAtLeast(48.dp)
                val bounds = control("播放").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                    .fetchSemanticsNode().boundsInRoot
                val root = canvas.fetchSemanticsNode().boundsInRoot
                if (width == 360) assertEquals(root.center.x, bounds.center.x, 2f)
                else assertTrue(bounds.center.x < root.center.x)
                bar.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                screen("$width-" + if (night) "dark" else "light")
            }
        }
        ui { size = DpSize(360.dp, 800.dp); carOverride = false }
        control("返回首页").performClick()
        control("设置").performClick()
        val toggle = compose.onNodeWithText("自动隐藏播放控件").performScrollTo().assertIsOn()
        toggle.performClick().assertIsOff()
        screen("settings-light", true)
        ui { dark = true; size = DpSize(720.dp, 1100.dp) }
        toggle.performScrollTo().assertIsOff()
        screen("settings-car-dark", true)
    }

    @Test fun naturalShortClipsShareOneInactivityTimer() {
        settings = WatchSettings(playCount = PlayCount(1))
        filtered(11)
        frame("011")
        frame("03")
        control("暂停").assertIsDisplayed()
        compose.waitUntilDoesNotExist(hasContentDescription("暂停"), 5000)
        // 切片缓冲时 isPlaying 会短暂为 false，第三条出帧后也必须保持隐藏。
        frame("07")
        control("暂停").assertDoesNotExist()
        await { ended }
        control("重新播放").assertIsDisplayed()
    }

    @Test fun tapDelayHideAndSheet() {
        settings = WatchSettings(playCount = PlayCount.unlimited)
        filtered(3)
        frame("03")
        canvas.performTouchInput { doubleClick() }
        canvas.performTouchInput { longClick() }
        Thread.sleep(500)
        assertTrue(ui { wantsPlay })
        control("每条播放次数，无限").performClick()
        waitFor(hasText("取消"))
        Thread.sleep(5200)
        click("取消")
        control("暂停").assertIsDisplayed()
        compose.waitUntilDoesNotExist(hasContentDescription("暂停"), 9000)
        canvas.performTouchInput { click() }
        waitFor(hasContentDescription("暂停"))
        canvas.performTouchInput { click() }
        await { !wantsPlay }
        ui { settings = settings.copy(autoHide = false) }
        control("播放").performClick()
        Thread.sleep(5800)
        control("暂停").assertIsDisplayed()
        assertTrue(ui { wantsPlay })
    }

    @Test fun previewCommitCancelAndLock() {
        settings = WatchSettings(playCount = PlayCount.unlimited)
        filtered(3)
        frame("03")
        control("暂停").performClick()
        val original = ui { turn }
        var seeks = 0
        ui {
            player!!.addListener(object : Player.Listener {
                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int,
                ) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) seeks++
                }
            })
        }
        canvas.performTouchInput {
            down(centerLeft + Offset(50f, 0f))
            moveTo(center)
        }
        waitFor(hasTestTag("seek-preview"))
        screen("preview")
        assertEquals(0, ui { seeks })
        canvas.performTouchInput { moveTo(center + Offset(0f, -250f)); up() }
        assertEquals(1, ui { seeks })
        assertSame(original, ui { turn })
        assertFalse(ui { wantsPlay })
        bar.performTouchInput { down(center); moveTo(centerLeft); cancel() }
        canvas.performTouchInput { down(center); moveBy(Offset(-140f, 0f)); cancel() }
        canvas.performTouchInput {
            down(0, center)
            moveBy(0, Offset(100f, 0f))
            down(1, center)
            up(1)
            up(0)
        }
        assertEquals(1, ui { seeks })
        bar.performTouchInput { click(center) }
        bar.performTouchInput { down(center); moveTo(centerLeft); up() }
        assertEquals(3, ui { seeks })
        assertEquals(0L, ui { position })
        bar.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(.7f)) }
        assertEquals(4, ui { seeks })
        assertTrue(ui { position > duration / 2 })
        canvas.performTouchInput { swipeUp() }
        await { turn?.id == "07" && frame && !playing }
        val last = ui { turn }
        canvas.performTouchInput { swipeUp() }
        assertSame(last, ui { turn })
        canvas.performTouchInput { swipeDown() }
        await { turn?.id == "03" && frame }
        assertEquals(0L, ui { player!!.currentPosition })
        assertFalse(ui { wantsPlay })
    }

    @Test fun staleSeekAfterLoopReplacementAndBackground() {
        filtered(3)
        frame("03")
        val first = ui { input }
        canvas.performTouchInput { down(center); moveBy(Offset(140f, 0f)) }
        waitFor(hasTestTag("seek-preview"))
        frame("03", 2)
        ui { toggle() }
        compose.onNodeWithTag("seek-preview").assertDoesNotExist()
        canvas.performTouchInput { up() }
        assertFalse(ui { seek(first, 1900) })
        for (replace in listOf(true, false)) {
            val token = ui { input }
            bar.performTouchInput { down(center) }
            waitFor(hasTestTag("seek-preview"))
            if (replace) {
                ui { move(true) }
                await { turn?.id == "07" && frame }
            } else {
                ui { leave(); enter() }
            }
            compose.onNodeWithTag("seek-preview").assertDoesNotExist()
            bar.performTouchInput { up() }
            assertFalse(ui { seek(token, 1500) })
            assertEquals(0L, ui { player!!.currentPosition })
        }
    }

    @Test fun rawMediaButtonsAndDisabledOrBackgroundSessions() {
        settings = WatchSettings(playCount = PlayCount.unlimited)
        filtered(3)
        frame("03")
        await { compose.activity.mediaController != null }
        val platform = ui { compose.activity.mediaController!! }
        val time = SystemClock.uptimeMillis()
        fun press(code: Int, offset: Long) {
            val down = time + offset
            repeat(3) {
                platform.dispatchMediaButtonEvent(KeyEvent(down, down + it, KeyEvent.ACTION_DOWN, code, it))
            }
            platform.dispatchMediaButtonEvent(KeyEvent(down, down + 3, KeyEvent.ACTION_UP, code, 0))
        }
        press(88, 0)
        await { turn?.index == 0 && playing }
        press(87, 4)
        press(87, 4)
        await { turn?.index == 1 && frame }
        Thread.sleep(300)
        assertEquals(1, ui { turn!!.index })
        ui { toggle() }
        press(88, 8)
        await { turn?.index == 0 && frame && !playing }
        press(87, 12)
        press(87, 16)
        await { turn?.index == 2 && frame && !playing }
        assertEquals(0L, ui { player!!.currentPosition })
        ui { settings = settings.copy(steeringEnabled = false) }
        await { mediaSession == null }
        press(88, 20)
        platform.transportControls.skipToPrevious()
        Thread.sleep(350)
        assertEquals(2, ui { turn!!.index })
        control("上一条").performClick()
        await { turn?.index == 1 && frame }
        ui { settings = settings.copy(steeringEnabled = true) }
        await { mediaSession != null && compose.activity.mediaController != null }
        val second = ui { compose.activity.mediaController!! }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertNull(ui { mediaSession })
        second.transportControls.skipToPrevious()
        Thread.sleep(350)
        assertEquals(1, ui { turn!!.index })
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        second.transportControls.skipToNext()
        Thread.sleep(350)
        assertEquals(1, ui { turn!!.index })
        assertFalse(ui { wantsPlay })
    }

    @Test fun directControllerUsesQueueFromSecondHalfAndNeverReplacesIt() {
        filtered(3)
        frame("03")
        val future = ui { MediaController.Builder(compose.activity, mediaSession!!.token).buildAsync() }
        val controller = future.get(10, TimeUnit.SECONDS)
        try {
            await { position > duration / 2 }
            ui {
                assertFalse(controller.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
                assertFalse(controller.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
                assertFalse(controller.isCommandAvailable(Player.COMMAND_SET_MEDIA_ITEM))
                assertFalse(controller.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS))
                assertFalse(controller.isCommandAvailable(Player.COMMAND_SEEK_TO_MEDIA_ITEM))
                assertNull(controller.currentMediaItem!!.localConfiguration)
                assertEquals("item-1", controller.currentMediaItem!!.mediaId)
                controller.seekToPrevious()
            }
            await { turn?.index == 0 && playing && frame }
            ui { toggle(); controller.seekToNextMediaItem() }
            await { turn?.index == 1 && frame && !playing && controller.currentMediaItemIndex == 1 }
            ui { controller.seekToPreviousMediaItem() }
            await { turn?.index == 0 && frame && !playing && controller.currentMediaItemIndex == 0 }
            ui { controller.seekToNext() }
            await { turn?.index == 1 && frame && !playing }
            assertEquals(0L, ui { player!!.currentPosition })
        } finally {
            ui { controller.release() }
        }
    }

    @Test fun focusSignalsRespectManualPauseSwitchAndStaleGain() {
        fakeFocus = true
        filtered(3)
        frame("03")
        val first = signal
        ui {
            player!!.volume = .65f
            first(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            first(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            assertEquals(.13f, player!!.volume, .001f)
            assertTrue(playing)
            first(AudioManager.AUDIOFOCUS_GAIN)
            assertEquals(.65f, player!!.volume, .001f)
            first(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            assertTrue(!playing && wantsPlay && mediaSession == null)
            first(AudioManager.AUDIOFOCUS_GAIN)
        }
        await { playing }
        ui {
            first(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            toggle()
            first(AudioManager.AUDIOFOCUS_GAIN)
            assertFalse(wantsPlay || playing)
            toggle()
            first(AudioManager.AUDIOFOCUS_LOSS)
        }
        await { playing }
        val second = signal
        ui {
            second(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            move(true)
            second(AudioManager.AUDIOFOCUS_GAIN)
        }
        await { turn?.index == 2 && frame }
        assertFalse(ui { wantsPlay || playing })
        ui { toggle() }
        await { playing }
        await { compose.activity.mediaController != null }
        val stale = ui { compose.activity.mediaController!! }
        ui {
            signal(AudioManager.AUDIOFOCUS_LOSS)
            signal(AudioManager.AUDIOFOCUS_GAIN)
            assertFalse(wantsPlay || playing)
            assertNull(mediaSession)
        }
        stale.transportControls.skipToPrevious()
        Thread.sleep(350)
        assertTrue(ui { turn!!.index == 2 && !playing && !wantsPlay })
    }

    @Test fun foregroundWindowAndGlobalDispatch() {
        settings = WatchSettings(playCount = PlayCount.unlimited)
        filtered(3)
        frame("03")
        await { compose.activity.mediaController != null }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun shell(cmd: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(cmd)
        ).bufferedReader().use { it.readText() }
        shell("input keyevent 88")
        await { turn?.index == 0 && playing }
        shell("input keyevent --longpress 87")
        Thread.sleep(350)
        assertEquals(1, ui { turn!!.index })
        shell("input keyevent 87")
        await { turn?.index == 2 && playing }
        val noTarget = shell("dumpsys media_session").contains("Media button session is null")
        shell("cmd media_session dispatch previous")
        Thread.sleep(450)
        val index = ui { turn!!.index }
        assertTrue(index in 1..2)
        instrumentation.sendStatus(0, android.os.Bundle().apply {
            putString("stream", "P3.2 global noTarget=$noTarget previous 2->$index")
        })
    }
}
