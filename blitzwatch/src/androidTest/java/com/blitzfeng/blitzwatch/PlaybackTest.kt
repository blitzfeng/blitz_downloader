package com.blitzfeng.blitzwatch

import android.graphics.Bitmap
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
                { online }, { settings })
            compose.activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size) then
                    DeviceConfigurationOverride.FontScale(if (size.width == 320.dp) 1.6f else 1f)) {
                    WatchTheme(true) {
                        val frame = if (size.width == 360.dp) Modifier.systemBarsPadding() else Modifier
                        Surface(frame.fillMaxSize()) {
                            WatchNavigation(WatchState(settings), DisplayMode(size.width >= 600.dp, true),
                                {}, {}, false, {}, {}, {}, connection = connection, library = repository,
                                playback = session, onCount = { settings = settings.copy(playCount = it) },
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
}
