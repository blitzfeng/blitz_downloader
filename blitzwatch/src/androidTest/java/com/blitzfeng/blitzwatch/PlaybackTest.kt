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
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

@OptIn(ExperimentalTestApi::class)
internal class PlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val phase = InstrumentationRegistry.getArguments().getString("p33Restart")
    private val marker = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "p33-restart.txt")
    private val fixture = if (phase == null) LibraryFixture() else LibraryFixture("p33-restart.db", phase == "write")
    private val site = PlaybackSite(if (phase == "read") marker.readLines()[0].toInt() else 0)
    private var size by mutableStateOf(DpSize(360.dp, 800.dp))
    private var settings by mutableStateOf(WatchSettings())
    @Volatile private var online = true
    // P3 使用同一 MP4 模拟所有作品，需要关闭缓存才能独立验证取址、失效及重试。
    private val networkOnly = com.blitzfeng.blitzwatch.playback.PlaybackCache(
        InstrumentationRegistry.getInstrumentation().targetContext, File(marker.parentFile, "p3-no-cache"),
        initialLimit = 0,
    )
    private var dark by mutableStateOf(true)
    private var carOverride by mutableStateOf(false)
    private var fakeFocus = false
    private var pictures = emptyMap<Cover, ByteArray>()
    private var rejectFocus = false
    private lateinit var signal: (Int) -> Unit
    private lateinit var session: PlaybackSession
    private lateinit var repository: MediaLibraryRepository

    private var sampleCount = 12
    private var refresh: Sample? = null
    private fun sample(sequence: Int = 1, authors: Map<Int, Int> = emptyMap()) =
        Sample(sampleCount, sequence, filterDemo = true, authorsByIndex = authors,
            tagName = if (sequence == 1) "自然" else "山野", cover = false, title = "山海来信 · ",
            movie = site.digest, pictures = pictures.keys.toList())

    @After fun close() {
        if (::session.isInitialized) {
            compose.runOnUiThread { session.close() }
            runBlocking { session.flush() }
        }
        networkOnly.release()
        fixture.close()
        site.close()
    }

    private fun render(seed: Boolean = true, home: Boolean = true) {
        if (seed) runBlocking { fixture.apply(sample(), site.scope) }
        compose.runOnUiThread {
            val owner = compose.activity.lifecycleScope
            repository = MediaLibraryRepository(owner, { fixture.db }, {
                LibraryRequest(site.scope, (refresh ?: sample(2)).decode(), { error("合成库") }) { it() }
            }) { false }
            val connection = ConnectionEditor(owner, site.cloud, repository::activate)
            val app = compose.activity.application
            val covers = CoverLoader(owner, { CoverStorage.get(app) }) { _, cover -> pictures.getValue(cover) }
            session = PlaybackSession(compose.activity.application, owner, repository, site.cloud::video,
                { online }, { settings }, cache = networkOnly) { changed ->
                if (rejectFocus) null else if (fakeFocus) {
                    signal = changed
                    ({})
                } else compose.activity.application.requestPlaybackFocus(changed)
            }
            compose.activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size) then
                    DeviceConfigurationOverride.FontScale(if (size.width == 320.dp) 1.6f else 1f)) {
                    WatchTheme(dark) {
                        val frame = if (size.width == 360.dp || p5Mode) Modifier.systemBarsPadding() else Modifier
                        Surface(frame.fillMaxSize()) {
                            WatchNavigation(WatchState(settings), DisplayMode(carOverride || size.width >= 600.dp, dark),
                                {}, {}, false, {}, {}, {}, connection = connection, library = repository,
                                playback = session, covers = covers, onCount = { settings = settings.copy(playCount = it) },
                                onAutoHide = { settings = settings.copy(autoHide = it) },
                                onShuffle = { settings = settings.copy(shuffle = it) },
                                onLoop = { settings = settings.copy(loop = it) },
                                onAutoResume = { settings = settings.copy(autoResume = it) },
                                onResumePlayback = { settings = settings.copy(resumePlayback = it) })
                        }
                    }
                }
            }
        }
        if (home) waitFor(hasTestTag("home-grid"))
    }

    private fun point() = runBlocking {
        session.flush()
        fixture.db.viewing().point(fixture.dao.find(site.scope)!!.localId)
    }

    private fun history() = runBlocking {
        session.flush()
        fixture.db.viewing().history(fixture.dao.find(site.scope)!!.localId).first()
    }

    private fun seedPoint(intent: PlayIntent, changed: Boolean = false) = runBlocking {
        val revision = fixture.apply(sample(), site.scope).library.revision
        val asset = fixture.db.film(revision, "03")!!.asset
        val ids = listOf("011", "03", "07")
        val round = Round("作者", ids, ids, false)
        val saved = PlaybackPoint(revision.localId, RECENT, round.key, round.source, false, "03",
            asset.sha256, asset.size, 1, 3, 2, 500, intent, System.currentTimeMillis())
        fixture.db.saveViewing(saved, round)
        if (changed) fixture.dao.writeAssets(listOf(asset.copy(sha256 = "0".repeat(64))))
    }

    @Test fun isolationClosesManagementDraft() {
        val lists = p5Render()
        val id = lists.revision.localId
        val key = runBlocking { lists.create("隔离样片", listOf("01")) }
        p5Click("播放列表")
        p5Click("隔离样片")
        p5Click("管理")
        p5Click("重命名")
        p5Name("未保存")
        val isolated = SyncPosition(id, "family", "g", 0, isolated = true, bindingRevision = 1)
        runBlocking { fixture.db.sync().write(isolated) }
        compose.waitUntilDoesNotExist(hasTestTag("playlist-name"), 5000)
        compose.waitUntilDoesNotExist(hasText("隔离样片"), 5000)
        runBlocking { fixture.db.sync().write(isolated.copy(isolated = false)) }
        p5Click("播放列表")
        waitFor(hasText("隔离样片"))
        compose.onAllNodesWithTag("playlist-name").assertCountEquals(0)
        assertEquals("隔离样片", runBlocking { fixture.db.playlists().find(id, key)!!.name })
    }

    @Test fun coldPlayingOnlyOnceAndPassiveBackground() {
        seedPoint(PlayIntent.PLAY)
        settings = WatchSettings(autoResume = true, resumePlayback = false)
        render(false, false)
        frame("03", 2)
        ui { leave() }
        assertEquals(PlayIntent.PLAY, point()!!.intent)
        ui { enter() }
        assertFalse(ui { playing || wantsPlay })
        control("返回首页").performClick()
        waitFor(hasTestTag("resume"))
        ui { dark = false; settings = settings.copy(resumePlayback = true) }
        compose.waitForIdle()
        assertFalse(ui { active })
        assertEquals(1, site.paths.size)
    }

    @Test fun coldDeniedFocusDoesNotRecordAnotherView() {
        seedPoint(PlayIntent.PLAY)
        settings = WatchSettings(autoResume = true)
        rejectFocus = true
        render(false, false)
        await { frame && !playing && !wantsPlay }
        assertEquals(PlayIntent.INTERRUPTED, point()!!.intent)
        assertEquals(500L, point()!!.positionMs)
        assertEquals(1, history().size)
    }

    @Test fun coldPausedKeepsManualPause() {
        seedPoint(PlayIntent.PAUSED)
        settings = WatchSettings(autoResume = true)
        render(false, false)
        await { frame && !playing && !wantsPlay }
        assertEquals(PlayIntent.PAUSED, point()!!.intent)
        assertEquals(500L, point()!!.positionMs)
    }

    @Test fun coldWithoutPointStaysHome() {
        settings = WatchSettings(autoResume = true)
        render()
        await { startupDecided }
        assertFalse(ui { active })
        assertTrue(site.paths.isEmpty())
    }

    @Test fun coldEndedDoesNotAutoplay() {
        seedPoint(PlayIntent.ENDED)
        settings = WatchSettings(autoResume = true)
        render(false)
        waitFor(hasContentDescription("重新播放"))
        await { startupDecided }
        assertFalse(ui { active })
        assertTrue(site.paths.isEmpty())
    }

    @Test fun changedContentDoesNotUseOldPosition() {
        seedPoint(PlayIntent.PLAY, changed = true)
        settings = WatchSettings(autoResume = true)
        render(false)
        waitFor(hasTestTag("resume"))
        await { startupDecided }
        assertFalse(ui { active })
        compose.onNodeWithTag("resume").performClick()
        await { error == PlaybackError.RESOURCE }
        assertTrue(site.paths.isEmpty())
        assertEquals(500L, point()!!.positionMs)
        control("列表").performClick()
        waitFor(hasTestTag("queue-07") and isEnabled())
        compose.onNodeWithTag("queue-07").performClick()
        frame("07")
    }

    @Test fun randomResumeAcrossProcesses() {
        settings = WatchSettings(shuffle = true, autoResume = true, autoHide = false)
        if (phase != "read") {
            filtered(3)
            frame("03", 2)
            await { position in 300..1700 }
            ui { toggle() }
            val ids = ui { round!!.ids }
            control("返回首页").performClick()
            waitFor(hasTestTag("resume"))
            val saved = point()!!
            assertEquals(PlayIntent.PAUSED, saved.intent)
            assertEquals(2L, saved.pass)
            assertEquals(1, history().size)
            if (phase == "write") {
                marker.writeText(listOf(java.net.URI(site.scope.site).port, ids.joinToString(","),
                    saved.positionMs, android.os.Process.myPid()).joinToString("\n"))
                return
            }
            compose.onNodeWithTag("resume").performClick()
            frame("03", 2)
            assertEquals(ids, ui { round!!.ids })
            return
        }
        val expected = marker.readLines()
        assertNotEquals(expected[3].toInt(), android.os.Process.myPid())
        settings = settings.copy(playCount = PlayCount(1))
        render(seed = false, home = false)
        await { frame && !playing && !wantsPlay }
        assertEquals(expected[1].split(","), ui { round!!.ids })
        assertEquals("03", ui { turn!!.id })
        assertEquals(2L, ui { turn!!.pass })
        assertEquals(expected[2].toLong(), ui { player!!.currentPosition })
        assertEquals(1, history().size)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("stream", "P3.3 PID ${expected[3]} -> ${android.os.Process.myPid()}, 轮序 ${expected[1]}, 第2遍 ${expected[2]} ms 暂停")
        })
        control("播放").performClick()
        frame(expected[1].split(",")[1])
        control("返回首页").performClick()
        waitFor(hasTestTag("resume"))
        ui { dark = false }
        compose.waitForIdle()
        assertFalse(ui { active })
        marker.delete()
    }

    @Test fun deniedFocusAndFailedNextKeepPlayableLastFrame() {
        settings = WatchSettings(playCount = PlayCount(1), autoHide = false)
        filtered(3)
        frame("03")
        ui { toggle(); rejectFocus = true; toggle() }
        assertFalse(ui { wantsPlay })
        assertEquals(PlayIntent.INTERRUPTED, point()!!.intent)
        val length = ui { duration }
        site.loginExpired = true
        ui { rejectFocus = false; toggle() }
        await { error == PlaybackError.LOGIN }
        val old = point()!!
        assertEquals("03", old.videoId)
        assertTrue(old.positionMs in 1 until length)
        assertEquals(1, history().size)
        site.loginExpired = false
        control("返回首页").performClick()
        waitFor(hasTestTag("resume"))
        compose.onNodeWithTag("resume").performClick()
        frame("03")
        frame("07")
        await { ended }
        assertEquals(PlayIntent.ENDED, point()!!.intent)
        assertEquals(listOf("07", "03"), history().map { it.videoId })
        control("返回首页").performClick()
        waitFor(hasContentDescription("重新播放"))
        compose.onNodeWithTag("resume").performClick()
        frame("011")
    }

    private fun waitFor(match: SemanticsMatcher) = compose.waitUntilExactlyOneExists(match, 15_000)
    private fun click(label: String) = compose.onNode(hasText(label) and hasClickAction()).performClick()
    private fun control(label: String) = compose.onNodeWithContentDescription(label)
    private fun <T> ui(block: PlaybackSession.() -> T) = compose.runOnUiThread { session.block() }
    private fun await(condition: PlaybackSession.() -> Boolean) {
        try {
            compose.waitUntil(15_000) { ui(condition) }
        } catch (e: ComposeTimeoutException) {
            val status = ui {
                "已决策=$startupDecided 已打开=$active 已出帧=$frame 播放=$playing 意图=$wantsPlay " +
                    "错误=$error 库就绪=${repository.state.value.revision != null} 遍=${turn?.pass} 位置=$position"
            }
            throw AssertionError(status, e)
        }
    }
    private fun frame(id: String, pass: Long = 1) {
        await { error != null || (frame && playing && turn?.id == id && turn?.pass == pass) }
        assertNull(ui { error })
    }

    private fun p33(name: String, sheet: Boolean = false) {
        if (InstrumentationRegistry.getArguments().getString("p33Screens") != "true") return
        compose.waitForIdle()
        Thread.sleep(450)
        val bitmap = if (sheet) InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            else compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "p33-$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private var p5Mode = false
    private fun p5(name: String) {
        if (InstrumentationRegistry.getArguments().getString("p5Screens") != "true") return
        compose.waitForIdle()
        Thread.sleep(400)
        val bitmap = if (name.startsWith("720-") || name.startsWith("1024-") || name == "narrow-car")
            compose.onRoot().captureToImage().asAndroidBitmap()
        else InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(compose.activity.cacheDir, "p5-$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun p5Click(label: String) {
        val match = hasText(label) and hasClickAction()
        waitFor(match)
        compose.onNode(match).performClick()
    }

    private fun p5Render(): PlaylistRepository {
        p5Mode = true
        pictures = (0..11).map { landscape(it) }.associateBy { it.reference() }
        settings = WatchSettings(playCount = PlayCount.unlimited, autoHide = false)
        render()
        val state = repository.state.value
        return repository.playlists(state.revision!!, state.session)
    }

    private fun p5Name(value: String) {
        waitFor(hasTestTag("playlist-name"))
        compose.onNodeWithTag("playlist-name").performTextReplacement(value)
    }

    @Test fun automaticDraftCancelSaveAndPending() {
        val lists = p5Render()
        p5Click("播放列表")
        p5Click("新建播放列表")
        p5Name("离线练习")
        p5Click("本机自动离线")
        p5Click("取消")
        assertTrue(runBlocking { lists.observe().first().isEmpty() })
        p5Click("新建播放列表")
        p5Name("离线练习")
        p5Click("本机自动离线")
        p5Click("创建")
        waitFor(hasText("播放全部"))
        fun enabled() = runBlocking { lists.observe().first().single().autoOffline }
        assertTrue(enabled())
        p5Click("管理")
        p5Click("本机自动离线")
        control("关闭管理播放列表").performClick()
        assertTrue(enabled())
        p5Click("管理")
        p5Click("本机自动离线")
        p5Click("保存自动离线设置")
        compose.waitUntil(5000) { !enabled() }
    }

    @Test fun p5LayoutsAndFilteredCreation() {
        val lists = p5Render()
        p5Click("作者")
        val author = hasAnyAncestor(hasTestTag("filter-panel")) and hasText("远山") and hasClickAction()
        waitFor(author)
        compose.onNode(author).performClick()
        waitFor(hasTestTag("result-count") and hasText("3"))
        p5Click("播放列表")
        waitFor(hasText("还没有播放列表"))
        p5Click("新建播放列表")
        p5Name("周末出发")
        p5Click("加入全部筛选结果（3 条）")
        p5("create")
        p5Click("创建")
        waitFor(hasText("播放全部"))
        val row = runBlocking { lists.observe().first().single() }
        val order = listOf("011", "07", "03")
        assertEquals(order, runBlocking { lists.members(row.playlistId, row.revision).map { it.videoId } })
        runBlocking {
            lists.create("海边散步", listOf("01", "02"))
            lists.create("晚风收藏", listOf("04", "05"))
        }
        p5Click("管理")
        p5Click("排序 / 移除")
        waitFor(hasTestTag("remove-03"))
        control("上移第2项").performClick()
        compose.onNodeWithTag("remove-07").performClick()
        p5("edit")
        p5Click("取消")
        assertEquals(order, runBlocking { lists.members(row.playlistId, row.revision).map { it.videoId } })
        p5Click("管理")
        p5Click("排序 / 移除")
        waitFor(hasTestTag("remove-03"))
        control("上移第2项").performClick()
        compose.onNodeWithTag("remove-07").performClick()
        p5Click("保存顺序")
        p5Click("撤销移除")
        waitFor(hasText("3 条 · 待同步"))
        control("关闭管理播放列表").performClick()
        waitFor(hasTestTag("home-grid"))
        for ((w, h) in listOf(360 to 800, 720 to 1100, 1024 to 600, 320 to 640)) {
            for (night in listOf(true, false)) {
                ui { size = DpSize(w.dp, h.dp); dark = night }
                p5Click("播放列表")
                waitFor(hasTestTag("playlists"))
                p5("$w-" + if (night) "dark" else "light")
                if (w >= 600) control("收起").performClick() else control("关闭我的播放列表").performClick()
                compose.waitUntilDoesNotExist(hasTestTag("playlists"), 5000)
            }
        }
        ui { carOverride = true }
        p5Click("播放列表")
        waitFor(hasTestTag("playlists"))
        p5("narrow-car")
        control("收起").performClick()
        p5Click("管理")
        waitFor(hasText("重命名"))
        p5("large-manage")
    }

    @Test fun p5ManageAndOrder() {
        val lists = p5Render()
        val a = runBlocking { lists.create("旅程") }
        val b = runBlocking { lists.create("夕阳") }
        p5Click("播放列表")
        p5Click("最近播放")
        p5Click("最近创建")
        waitFor(hasTestTag("playlists"))
        p5Click("最近创建")
        p5Click("手动排序")
        p5Click("调整列表顺序")
        control("上移第2项").performClick()
        p5Click("保存顺序")
        waitFor(hasTestTag("playlists"))
        assertEquals(listOf(b, a), runBlocking { lists.observe().first().map { it.playlistId } })
        p5Click("旅程")
        p5Click("管理")
        p5Click("重命名")
        p5Name("春日")
        p5Click("保存")
        waitFor(hasText("春日"))
        p5Click("管理")
        p5Click("添加视频")
        waitFor(hasTestTag("add-011"))
        compose.onNodeWithTag("add-011").performClick()
        compose.onNodeWithTag("add-010").performClick()
        p5Click("加入（2）")
        waitFor(hasTestTag("result-count") and hasText("2"))
        p5Click("播放全部")
        frame("011")
        assertEquals(listOf("011", "010"), ui { round!!.ids })
        control("返回首页").performClick()
        p5Click("全部")
        p5Click("山海来信 · 9")
        frame("09")
        canvas.performTouchInput { doubleClick() }
        waitFor(hasText("已加入「春日」 · 待同步"))
        val shown = SystemClock.elapsedRealtime()
        compose.waitUntilDoesNotExist(hasText("撤销"), 8000)
        assertTrue(SystemClock.elapsedRealtime() - shown in 3500L..6500L)
        assertTrue(ui { wantsPlay })
        assertEquals(setOf(a), runBlocking { lists.assignment("09").relations.keys })
    }

    @Test fun p5ResumeAndFilteredSources() {
        val lists = p5Render()
        val ids = listOf("00", "01", "02", "03")
        val a = runBlocking { lists.create("甲表", ids) }
        val b = runBlocking { lists.create("乙表", ids.reversed()) }
        fun whole(key: String) = runBlocking {
            session.flush()
            fixture.db.viewing().point(lists.revision.localId, "playlist/$key")
        }
        p5Click("播放列表")
        p5Click("甲表")
        p5Click("山海来信 · 1")
        frame("01", 2)
        ui { toggle(); assertTrue(seek(input, 700)) }
        control("返回首页").performClick()
        waitFor(hasTestTag("playlist-resume"))
        val first = whole(a)!!
        assertEquals(2L, first.pass)
        assertEquals(700L, first.positionMs)
        p5Click("播放列表")
        p5Click("乙表")
        p5Click("山海来信 · 1")
        frame("01")
        ui { toggle(); assertTrue(seek(input, 350)) }
        control("返回首页").performClick()
        waitFor(hasTestTag("playlist-resume"))
        assertEquals(350L, whole(b)!!.positionMs)
        p5Click("播放列表")
        p5Click("甲表")
        waitFor(hasTestTag("playlist-resume"))
        for (type in listOf("标签", "搜索", "作者")) {
            when (type) {
                "作者" -> {
                    p5Click(type)
                    val match = hasAnyAncestor(hasTestTag("filter-panel")) and hasText("远山") and hasClickAction()
                    waitFor(match)
                    compose.onNode(match).performClick()
                }
                "标签" -> { p5Click(type); p5Click("自然"); p5Click("查看 2 条") }
                else -> {
                    control(type).performClick()
                    waitFor(hasTestTag("filter-input"))
                    compose.onNodeWithTag("filter-input").performTextReplacement("来信 · 3")
                    p5Click("查看 1 条")
                }
            }
            p5Click("播放筛选结果")
            frame(if (type == "标签") "01" else "03")
            if (type == "作者") {
                val before = runBlocking { lists.assignment("03").relations }
                assertEquals(setOf(a, b), before.keys)
                canvas.performTouchInput { doubleClick() }
                // 甲表是本次筛选播放来源，最后真正加过视频的是乙表。
                waitFor(hasText("已在「乙表」中"))
                assertEquals(before, runBlocking { lists.assignment("03").relations })
                assertEquals(listOf("03"), ui { round!!.ids })
                control("返回首页").performClick()
                waitFor(hasTestTag("resume"))
                assertEquals(Origin(a, 0, true), point()!!.origin)
                assertEquals(first, whole(a))
                compose.onNodeWithTag("resume").performClick()
                frame("03")
                assertEquals(listOf("03"), ui { round!!.ids })
            }
            control("返回首页").performClick()
            waitFor(hasTestTag("resume"))
            assertEquals(Origin(a, 0, true), point()!!.origin)
            assertEquals(first, whole(a))
            assertEquals(a, runBlocking { lists.observe().first().single { it.recent }.playlistId })
            p5Click("返回整表")
        }
        ui { settings = settings.copy(playCount = PlayCount(1)) }
        compose.onNodeWithTag("playlist-resume").performClick()
        frame("01", 2)
        frame("02")
        ui { toggle() }
        control("列表").performClick()
        waitFor(hasTestTag("queue-01") and isEnabled())
        compose.onNodeWithTag("queue-01").performClick()
        await { frame && turn?.id == "01" && !playing }
        control("播放").performClick()
        frame("01")
        control("返回首页").performClick()
        waitFor(hasTestTag("playlist-resume"))
        runBlocking { lists.save(a, 1, listOf("03", "00")) }
        compose.onNodeWithTag("playlist-resume").performClick()
        frame("03")
        assertEquals(listOf("03", "00"), ui { round!!.ids })
        control("返回首页").performClick()
        waitFor(hasTestTag("playlist-resume"))
        runBlocking { lists.save(a, 2, emptyList()) }
        compose.onNodeWithTag("playlist-resume").performClick()
        waitFor(hasText("没有后续作品，请重新选择"))
        assertFalse(ui { active })
        compose.onNodeWithTag("resume").performClick()
        frame("03")
        assertEquals(listOf("03", "00"), ui { round!!.ids })
    }

    @Test fun p92bQuickFeedbackAcrossWidths() {
        val lists = p5Render()
        val name = "沿海公路与周末的晚霞，留给下一段旅程的风景"
        runBlocking { lists.create(name, listOf("01")) }
        p5Click("山海来信 · 11")
        frame("011")
        for ((w, h) in listOf(360 to 800, 720 to 1100, 320 to 640)) {
            // 切换尺寸前等待上一轮提示消失，避免窄屏大字提示盖住双击落点。
            compose.waitUntilDoesNotExist(hasText("已撤销"), 8000)
            ui { size = DpSize(w.dp, h.dp) }
            compose.waitForIdle()
            canvas.performTouchInput { doubleClick(center.copy(y = height * .35f)) }
            val message = "已加入「$name」 · 待同步"
            waitFor(hasText(message))
            val change = compose.onNodeWithText("更改").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val undo = compose.onNodeWithText("撤销").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val status = compose.onNodeWithText(message).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(change.right <= undo.left)
            if (w >= 600) assertTrue(change.right <= status.left) else assertTrue(status.bottom <= change.top)
            // 模拟器写入大图耗时可能超过五秒。先捕获画面，操作完再压缩到磁盘。
            val bitmap = if (InstrumentationRegistry.getArguments().getString("p5Screens") == "true")
                InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() else null
            compose.onNodeWithText("撤销").performClick()
            waitFor(hasText("已撤销"))
            assertTrue(runBlocking { lists.assignment("011").relations.isEmpty() })
            if (bitmap != null) File(compose.activity.cacheDir, "p5-$w-quick.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
    }

    @Test fun p5QuickChangeAfterCutAndRecycle() {
        val lists = p5Render()
        val b = runBlocking { lists.create("海边散步", listOf("011")) }
        val a = runBlocking { lists.create("周末出发", listOf("01", "02")) }
        p5Click("播放列表")
        p5Click("海边散步")
        p5Click("播放全部")
        frame("011")
        control("返回首页").performClick()
        waitFor(hasTestTag("resume"))
        p5Click("播放列表")
        p5Click("周末出发")
        waitFor(hasText("播放全部"))
        p5Click("全部")
        p5Click("山海来信 · 11")
        frame("011")
        val queue = ui { round }
        canvas.performTouchInput { doubleClick() }
        waitFor(hasText("已加入「周末出发」 · 待同步"))
        p5("quick")
        ui { move(true) }
        await { frame && turn?.id != "011" }
        p5Click("更改")
        waitFor(hasText("更改播放列表"))
        p5("change")
        p5Click("海边散步")
        waitFor(hasText("已保存在本机 · 待同步"))
        assertEquals(setOf(b), runBlocking { lists.assignment("011").relations.keys })
        val next = ui { turn!!.id }
        canvas.performTouchInput { doubleClick() }
        waitFor(hasText("撤销"))
        ui { move(false) }
        frame("011")
        p5Click("撤销")
        waitFor(hasText("已撤销"))
        assertTrue(runBlocking { lists.assignment(next).relations.isEmpty() })
        assertSame(queue, ui { round })
        assertTrue(ui { wantsPlay })
        canvas.performTouchInput { longClick() }
        p5Click("周末出发")
        p5Click("取消")
        assertEquals(setOf(b), runBlocking { lists.assignment("011").relations.keys })
        control("更多操作").performClick()
        p5Click("加入播放列表")
        waitFor(hasText("已加入「周末出发」 · 待同步"))
        compose.onNodeWithText("更改播放列表").assertDoesNotExist()
        compose.onNodeWithText("撤销").assertIsDisplayed()
        assertEquals(setOf(a, b), runBlocking { lists.assignment("011").relations.keys })
        control("列表").performClick()
        p5Click("加入播放列表")
        waitFor(hasText("已在「周末出发」中"))
        compose.onNodeWithText("撤销").assertDoesNotExist()
        p5Click("更改")
        p5Click("新建播放列表")
        p5Name("另存")
        p5Click("创建并加入")
        waitFor(hasText("已保存在本机 · 待同步"))
        val extra = runBlocking { lists.observe().first().single { it.name == "另存" }.playlistId }
        assertEquals(setOf(a, b, extra), runBlocking { lists.assignment("011").relations.keys })
        canvas.performTouchInput { doubleClick() }
        waitFor(hasText("已在「另存」中"))
        assertSame(queue, ui { round })
        control("返回首页").performClick()
        waitFor(hasTestTag("resume"))
        p5Click("播放列表")
        p5Click("另存")
        p5Click("管理")
        p5Click("删除列表")
        p5Click("确认删除")
        waitFor(hasText("回收站"))
        p5("trash")
        control("关闭回收站").performClick()
        waitFor(hasTestTag("resume"))
        val saved = point()!!
        compose.onNodeWithTag("resume").performClick()
        await { frame && playing && turn?.id == saved.videoId && turn!!.pass >= saved.pass }
        canvas.performTouchInput { doubleClick() }
        waitFor(hasText("尚未加入，请选择播放列表"))
        p5Click("更改")
        waitFor(hasText("更改播放列表"))
        p5Click("新建播放列表")
        p5Name("另存")
        p5Click("创建并加入")
        waitFor(hasText("已保存在本机 · 待同步"))
        control("返回首页").performClick()
        p5Click("播放列表")
        p5Click("回收站")
        p5Click("恢复")
        p5Click("确认恢复")
        waitFor(hasText("名称已存在，请改名"))
        p5Name("重拾周末")
        p5Click("确认恢复")
        waitFor(hasText("重拾周末"))
        assertEquals(extra, runBlocking { lists.observe().first().single { it.name == "重拾周末" }.playlistId })
    }

    @Test fun queueDetailsBothLayoutsAndHistoryClearing() {
        pictures = (0..11).map { landscape(it) }.associateBy { it.reference() }
        settings = WatchSettings(autoHide = false)
        render()
        click("山海来信 · 11")
        frame("011")
        ui { toggle() }
        val first = point()!!
        val player = ui { player }
        control("更多操作").performClick()
        click("视频详情")
        waitFor(hasText("分辨率"))
        p33("phone-details", true)
        control("关闭视频详情").performClick()
        assertSame(player, ui { this.player })
        control("播放顺序").performClick()
        click("列表循环")
        click("随机播放")
        waitFor(hasText("随机播放") and isOn())
        p33("phone-order", true)
        click("随机播放")
        control("关闭播放顺序").performClick()
        assertTrue(settings.loop)
        assertSame(player, ui { this.player })
        control("列表").performClick()
        waitFor(hasTestTag("queue-010") and isEnabled())
        compose.onNodeWithTag("queue-010").performClick()
        await { turn?.id == "010" && frame && !playing }
        assertEquals(first.videoId, point()!!.videoId)
        assertEquals(1, history().size)
        control("播放").performClick()
        frame("010")
        control("返回首页").performClick()
        waitFor(hasTestTag("resume"))
        waitFor(hasContentDescription("刚刚播放"))
        for ((w, h) in listOf(360 to 800, 720 to 1100, 320 to 640)) {
            for (night in listOf(true, false)) {
                ui { size = DpSize(w.dp, h.dp); dark = night }
                waitFor(hasTestTag("home-grid"))
                compose.onNodeWithTag("resume").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                val name = "$w-" + if (night) "dark" else "light"
                p33(name)
                click("列表")
                waitFor(hasTestTag("queue-010") and isSelected())
                p33("$name-queue", true)
                control("关闭播放队列").performClick()
            }
        }
        ui { size = DpSize(360.dp, 800.dp) }
        click("列表")
        waitFor(hasTestTag("queue-list"))
        val queue = compose.onNodeWithTag("queue-list")
        queue.performTouchInput { swipeUp() }
        queue.performScrollToIndex(11)
        waitFor(hasTestTag("queue-00") and isEnabled())
        compose.onNodeWithTag("queue-00").assertIsDisplayed()
        // 大幅向下甩动会经嵌套滚动关闭底部弹层，回到首行使用列表的无障碍滚动动作。
        queue.performScrollToIndex(0)
        waitFor(hasTestTag("queue-011") and isEnabled())
        compose.onNodeWithTag("queue-011").performClick()
        frame("011")
        control("返回首页").performClick()
        waitFor(hasTestTag("resume"))
        assertEquals(listOf("011", "010", "011"), history().map { it.videoId })
        control("设置").performClick()
        compose.onNodeWithText("列表循环").performScrollTo().assertIsOn()
        compose.onNodeWithText("启动自动续播").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithText("播放历史").performScrollTo().performClick()
        waitFor(hasText("今天"))
        p33("phone-history")
        click("清除")
        click("取消")
        assertEquals(3, history().size)
        click("清除")
        compose.onNodeWithText("同时清除续播进度").assertIsOff()
        p33("clear", true)
        click("确认清除")
        waitFor(hasText("暂无播放历史"))
        val retained = point()!!
        click("清除")
        click("同时清除续播进度")
        click("确认清除")
        assertNull(point())
        assertEquals(2, runBlocking { fixture.db.viewing().watchedCount(retained.localId).first() })
        control("返回设置").performClick()
        control("返回首页").performClick()
        waitFor(hasTestTag("home-grid"))
        compose.onNodeWithTag("resume").assertDoesNotExist()
        compose.onNodeWithContentDescription("刚刚播放").assertDoesNotExist()
        compose.onNodeWithText("山海来信 · 11").assertIsDisplayed()
    }

    @Test fun pausedPreviewHighlightsOnlyThisReturn() {
        filtered(3)
        frame("03")
        ui { toggle(); move(true) }
        await { frame && !playing && turn?.id == "07" }
        control("返回首页").performClick()
        waitFor(hasText("山海来信 · 7") and hasContentDescription("刚刚播放"))
        assertEquals("03", point()!!.videoId)
        control("设置").performClick()
        control("返回首页").performClick()
        waitFor(hasText("山海来信 · 3") and hasContentDescription("刚刚播放"))
    }

    @Test fun watchedQueriesAfterRealFrame() {
        render()
        fun filter(label: String, total: Int) {
            click("标签")
            val list = compose.onNodeWithTag("filter-options")
            list.performScrollToNode(hasText(label))
            click(label)
            waitFor(hasText("查看 $total 条"))
            click("查看 $total 条")
        }
        filter("未看", 12)
        click("山海来信 · 6")
        frame("06")
        control("返回首页").performClick()
        waitFor(hasTestTag("result-count") and hasText("11"))
        compose.onNodeWithText("山海来信 · 6").assertDoesNotExist()
        compose.onNodeWithTag("resume").assertExists()
        filter("已看", 1)
        waitFor(hasTestTag("result-count") and hasText("1"))
        waitFor(hasContentDescription("刚刚播放"))
    }

    @Test fun immediateExitAndMissingDetails() {
        site.loginExpired = true
        filtered(3)
        await { error == PlaybackError.LOGIN }
        assertNull(point())
        assertTrue(history().isEmpty())
        control("更多操作").performClick()
        click("视频详情")
        waitFor(hasText("分辨率"))
        compose.onAllNodesWithText("未知").assertCountEquals(2)
        control("关闭视频详情").performClick()
        site.loginExpired = false
        click("重试")
        frame("03")
        ui {
            toggle()
            assertTrue(seek(input, 850))
            move(true)
            move(false)
            close()
        }
        val saved = point()!!
        assertEquals("03", saved.videoId)
        assertEquals(850L, saved.positionMs)
        assertEquals(PlayIntent.PAUSED, saved.intent)
        assertEquals("03", history().single().videoId)
    }

    @Test fun loopWrapUsesSameControllerCommandsAndKeepsPause() {
        settings = WatchSettings(loop = true, autoHide = false)
        filtered(7)
        frame("07")
        ui { toggle() }
        val pending = ui { MediaController.Builder(compose.activity, mediaSession!!.token).buildAsync() }
        val controller = pending.get(10, TimeUnit.SECONDS)
        try {
            ui {
                assertTrue(controller.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
                controller.seekToNextMediaItem()
            }
            await { turn?.id == "011" && frame && !wantsPlay }
            ui { controller.seekToPreviousMediaItem() }
            await { turn?.id == "07" && frame && !wantsPlay }
            assertEquals(1L, ui { turn!!.pass })
            assertEquals(1, history().size)
        } finally {
            ui { controller.release() }
        }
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

    @Test fun filteredSecondItemResumesBeforeOpeningQueue() {
        filtered(3)
        frame("03")
        val ids = listOf("011", "03", "07")
        assertEquals(ids, ui { round!!.ids })
        val queue = compose.onAllNodesWithTag("queue-list")
        queue.assertCountEquals(0)
        ui { toggle(); assertTrue(seek(input, 1100)) }
        control("返回首页").performClick()
        waitFor(hasTestTag("resume"))
        val saved = point()!!
        assertEquals("03", saved.videoId)
        assertEquals("作者", saved.source)
        assertEquals(1, saved.ordinal)
        assertEquals(1100L, saved.positionMs)
        compose.onNodeWithTag("resume").performClick()
        frame("03")
        ui {
            assertEquals(ids, round!!.ids)
            assertTrue(player!!.currentPosition >= saved.positionMs)
            toggle()
        }
        queue.assertCountEquals(0)
        control("列表").performClick()
        waitFor(hasTestTag("queue-list"))
        queue.assertCountEquals(1)
        compose.onNodeWithText("作者 · 第 2 / 3 条").assertIsDisplayed()
        compose.onNodeWithTag("queue-03").assertIsSelected()
        for (id in ids) compose.onNodeWithTag("queue-$id").assertExists()
    }

    @Test fun refreshThenSwitchOutsideAuthorKeepsGridOffset() {
        sampleCount = 120
        pictures = listOf(landscape(1)).associateBy { it.reference() }
        render()
        click("作者")
        val author = hasAnyAncestor(hasTestTag("filter-panel")) and hasText("远山") and hasClickAction()
        waitFor(author)
        compose.onNode(author).performClick()
        waitFor(hasTestTag("result-count") and hasText("30"))
        val grid = compose.onNodeWithTag("home-grid")
        grid.performTouchInput { swipeDown(durationMillis = 500) }
        compose.waitUntil(15000) { repository.state.value.revision?.sequence == 2L }
        waitFor(hasTestTag("result-count") and hasText("30"))
        waitFor(hasText("山海来信 · 119"))
        grid.performScrollToIndex(14)
        val title = "山海来信 · 63"
        waitFor(hasText(title))
        grid.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 70f) }
        fun offset() = compose.onNodeWithText(title).getUnclippedBoundsInRoot().top - grid.getUnclippedBoundsInRoot().top
        val before = offset()
        assertTrue(before < 0.dp)
        click(title)
        frame("063")
        control("下一条").performClick()
        frame("059")
        ui {
            toggle()
            // 当前视频仍在库中，新版把作者从远山改为夏川，筛选结果应排除它。
            refresh = sample(3, mapOf(59 to 1))
            repository.refresh()
        }
        compose.waitUntil(15000) { repository.state.value.revision?.sequence == 3L }
        assertEquals("059", ui { turn!!.id })
        control("返回首页").performClick()
        fun checkGrid() {
            waitFor(hasTestTag("result-count") and hasText("29"))
            waitFor(hasText(title))
            assertEquals(before, offset())
            control("移除远山").assertExists()
            control("刚刚播放").assertDoesNotExist()
            compose.onNodeWithText("山海来信 · 59").assertDoesNotExist()
            compose.onNodeWithText("山海来信 · 55").assertExists()
        }
        checkGrid()
        ui { dark = false }
        checkGrid()
        ui { dark = true }
        checkGrid()

        // 同一筛选下改播仍在结果中的下一条，返回应标记当前卡片。
        click(title)
        frame("063")
        control("下一条").performClick()
        frame("055")
        control("返回首页").performClick()
        val current = hasText("山海来信 · 55") and hasContentDescription("刚刚播放")
        waitFor(current)
        val marked = compose.onNode(current).getUnclippedBoundsInRoot().top
        ui { dark = false }
        waitFor(current)
        assertEquals(marked, compose.onNode(current).getUnclippedBoundsInRoot().top)
        control("移除远山").assertExists()
        waitFor(hasTestTag("result-count") and hasText("29"))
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
        frame("011")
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
        await { player != null && site.paths.isNotEmpty() }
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

    private fun fontSize(text: String): Float {
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText(text, substring = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        return layouts.single().layoutInput.style.fontSize.value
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
                assertTrue(fontSize("@") > fontSize("山海来信 · 3"))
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
        waitFor(hasText("尚未加入，请选择播放列表"))
        compose.onNodeWithText("加入播放列表").assertDoesNotExist()
        compose.onNodeWithText("撤销").assertDoesNotExist()
        p5Click("更改")
        waitFor(hasText("还没有播放列表"))
        control("关闭更改播放列表").performClick()
        canvas.performTouchInput { longClick() }
        waitFor(hasText("加入播放列表"))
        control("关闭加入播放列表").performClick()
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
