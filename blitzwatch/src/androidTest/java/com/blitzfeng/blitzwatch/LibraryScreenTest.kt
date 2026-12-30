package com.blitzfeng.blitzwatch

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import androidx.room.withTransaction
import java.util.UUID
import com.blitzfeng.blitzwatch.ui.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
internal class LibraryScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val fixture = LibraryFixture()
    private lateinit var repository: MediaLibraryRepository
    private var prefs by mutableStateOf(WatchSettings())
    private var size by mutableStateOf(DpSize(360.dp, 800.dp))
    private var dark by mutableStateOf(false)
    @Volatile private var failure: Problem? = null
    private val settings = hasText("设置") or hasContentDescription("设置")
    private val connections = object : Connections {
        override suspend fun restore() = demo
        override suspend fun login(site: String, username: String, password: String) = error("无外部连接")
        override suspend fun recheck(saved: LibraryScope) = error("无外部连接")
    }

    @After fun close() = fixture.close()

    private val checks = java.util.concurrent.atomic.AtomicInteger()
    private val requests = java.util.concurrent.atomic.AtomicInteger()
    private val gate = kotlinx.coroutines.CompletableDeferred<Unit>()

    private var readFailed by mutableStateOf(false)
    private var failures by mutableStateOf(emptySet<Preference>())

    private fun render(withSync: Boolean = false, restart: Boolean = false) {
        runBlocking {
            val rev = fixture.apply(Sample(3, cover = false)).library.revision
            if (restart) {
                fixture.db.sync().log(SyncRecord(localId = rev.localId, at = 1000, reason = "启动",
                    summary = SyncIssue.NETWORK.hint))
                fixture.reopen()
            }
        }
        compose.runOnUiThread {
            val owner = compose.activity.lifecycleScope
            repository = MediaLibraryRepository(owner, { fixture.db }, {
                checks.incrementAndGet()
                failure?.let { fail(it) }
                LibraryRequest(demo, Sample(28, 2, cover = false).decode(), { error("无外部连接") }) { it() }
            }) { false }
            if (withSync) {
                repository.sync = SyncCoordinator(owner, { fixture.db }, repository.state) { _, _ ->
                    if (requests.incrementAndGet() == 2) gate.await()
                    throw SyncFailure(SyncIssue.MISSING)
                }
            }
            val editor = ConnectionEditor(owner, connections, repository::activate)
            compose.activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size) then
                    DeviceConfigurationOverride.FontScale(if (size.width == 320.dp) 1.6f else 1f)) {
                    WatchTheme(dark) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            WatchNavigation(
                                WatchState(prefs, readFailed, temporary = readFailed, failed = failures),
                                DisplayMode(size.width != 360.dp, dark), {}, {}, false, {}, {}, { readFailed = false },
                                onOrder = { prefs = prefs.copy(order = it) },
                                onCount = { prefs = prefs.copy(playCount = it) },
                                connection = editor, library = repository, onCheckOnStart = { prefs = prefs.copy(checkOnStart = it) },
                            )
                        }
                    }
                }
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("home-grid"), 15000)
    }

    private fun waitFor(text: String) = compose.waitUntilExactlyOneExists(hasText(text, substring = true), 15000)
    private fun action(label: String) = compose.onNodeWithText(label).apply {
        if (compose.onAllNodesWithTag("home-grid").fetchSemanticsNodes().isEmpty()) performScrollTo()
    }.assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)

    private fun capture(name: String) {
        val args = InstrumentationRegistry.getArguments()
        val prefix = when {
            args.getString("p82Screens") == "true" -> "p82"
            args.getString("p12Screens") == "true" -> "p12"
            else -> return
        }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "$prefix-$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun correctRejectedRestoreFromSettings() {
        render()
        val rev = repository.state.value.revision!!
        val store = repository.playlists(rev, repository.state.value.session)
        val key = UUID.randomUUID().toString()
        val db = fixture.db
        val rejected = runBlocking {
            val row = RemoteList(key, 2, "原名", 1, 1, System.currentTimeMillis(), null, emptyList())
            db.withTransaction {
                SyncProjection(db, rev.localId).apply(PlaylistAccess("family", "g", 2, true, ""),
                    Page(2, false, listOf(Event(key, 2, row))), true, null)
            }
            store.restore(key, db.playlists().find(rev.localId, key)!!.revision, "原名")
            db.playlists().pending(rev.localId).single().also {
                db.sync().write(Submission(it.operationId, "g", "NAME", 1))
            }
        }
        compose.onNode(settings).performClick()
        action("数据同步").performClick()
        compose.onNodeWithTag("sync-content").performScrollToNode(hasText("核对「原名」"))
        waitFor("核对「原名」")
        compose.onNodeWithText("核对「原名」").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("playlist-name"), 5000)
        compose.onNodeWithTag("playlist-name").performTextReplacement("新名称")
        compose.onNodeWithText("更名恢复").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("playlist-name"), 5000)
        runBlocking {
            val corrected = db.playlists().pending(rev.localId).single()
            assertNotEquals(rejected.operationId, corrected.operationId)
            assertEquals(key, corrected.playlistId)
            assertEquals("新名称", db.playlists().find(rev.localId, key)!!.name)
        }
    }

    @Test fun dualLayoutsDayNightLargeTextAndReturn() {
        render()
        for ((w,h) in listOf(360 to 800, 720 to 1100, 1024 to 600, 320 to 640)) {
            for (night in listOf(false, true)) {
                compose.runOnIdle { size = DpSize(w.dp, h.dp); dark = night }
                val label = "$w-" + if (night) "dark" else "light"
                compose.waitUntilExactlyOneExists(hasTestTag("home-grid"), 15000)
                compose.onNodeWithContentDescription("上次成功检查", substring = true)
                    .assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                capture("home-$label")
                compose.onNode(settings).assertIsDisplayed().performClick()
                action("网盘配置")
                val update = compose.onNodeWithText("立即同步")
                val bounds = update.assertIsEnabled().assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
                compose.onNodeWithText("上次成功检查", substring = true).assertExists()
                capture("settings-$label")
                val last = compose.onNodeWithText("当前为", substring = true).performScrollTo().assertIsDisplayed()
                assertTrue(last.getBoundsInRoot().bottom <= bounds.top)
                assertEquals(bounds, update.getUnclippedBoundsInRoot())
                capture("last-$label")
                action("启动时检查视频库").assertIsOn().performClick()
                action("启动时检查视频库").assertIsOff().performClick()
                compose.onNodeWithContentDescription("返回首页").assertIsDisplayed().performClick()
                compose.onNodeWithText("全部").assertIsSelected()
            }
        }
    }

    @Test fun syncLayoutsConflictAndReturn() {
        render()
        val rev = repository.state.value.revision!!
        val store = repository.playlists(rev, repository.state.value.session)
        val now = System.currentTimeMillis()
        val source = UUID.randomUUID().toString()
        val copy = UUID.randomUUID().toString()
        val dao = fixture.db.sync()
        runBlocking {
            val rows = listOf(
                RemoteList(source, 2, "晚风", 1, 1, now, null, emptyList()),
                RemoteList(copy, 1, "晚风（冲突副本 1）", 2, 0, null, source, listOf(RemoteMember("01", copy)))
            )
            fixture.db.withTransaction {
                SyncProjection(fixture.db, rev.localId).apply(PlaylistAccess("family", "g", 3, true, "服务备份失败"),
                    Page(3, false, rows.map { Event(it.id, it.version, it) }), true, null)
                dao.write(dao.position(rev.localId)!!.copy(success = now))
                dao.log(SyncRecord(localId = rev.localId, at = now, reason = "立即同步", summary = "接收 2 条 · 提交 1 条"))
            }
            store.create("通勤")
        }
        for ((w,h) in listOf(360 to 800, 720 to 1100, 1024 to 600, 320 to 640)) {
            for (night in listOf(false, true)) {
                compose.runOnIdle { size = DpSize(w.dp, h.dp); dark = night }
                compose.onNode(settings).performClick()
                action("数据同步").performClick()
                compose.onNodeWithTag("sync-content").performScrollToNode(hasText("服务备份失败"))
                waitFor("服务备份失败")
                val body = compose.onNodeWithTag("sync-content")
                fun reveal(label: String) {
                    body.performScrollToNode(hasText(label))
                    compose.onNodeWithText(label).assertIsDisplayed()
                }
                fun save(label: String) {
                    if (InstrumentationRegistry.getArguments().getString("p72Screens") != "true") return
                    compose.waitForIdle()
                    val image = compose.onRoot().captureToImage().asAndroidBitmap()
                    File(compose.activity.cacheDir, "p72-$w-$night-$label.png").outputStream().use {
                        check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                }
                compose.onNodeWithContentDescription("返回设置").assertHeightIsAtLeast(48.dp)
                val button = compose.onNodeWithText("立即同步")
                val bounds = button.assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
                assertTrue(body.getUnclippedBoundsInRoot().bottom <= bounds.top)
                body.performScrollToIndex(0)
                capture("sync-$w-$night")
                save("summary")
                reveal("同步记录")
                assertEquals(bounds, button.assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot())
                capture("records-$w-$night")
                save("history")
                reveal("晚风（冲突副本 1）")
                compose.onNodeWithText("晚风（冲突副本 1）").performClick()
                waitFor("管理播放列表")
                compose.onNodeWithContentDescription("关闭管理播放列表").performClick()
                reveal("回收站")
                compose.onNodeWithText("回收站").performClick()
                waitFor("可恢复至")
                compose.onNodeWithText("恢复").assertIsEnabled()
                compose.onNodeWithContentDescription("关闭回收站").performClick()
                compose.onNodeWithContentDescription("返回设置").performClick()
                compose.onNodeWithContentDescription("返回首页").performClick()
                compose.waitUntilExactlyOneExists(hasTestTag("home-grid"), 15000)
            }
        }
    }

    @Test fun failuresKeepSnapshotAndNoticeOnlyOnceOnHome() {
        render()
        failure = Problem.NETWORK
        action("检查更新").performClick()
        waitFor("已保留本机资料")
        compose.onNodeWithText("3").assertExists()
        failure = Problem.EXPIRED
        action("重试").performClick()
        waitFor("会话失效")
        action("重新登录").performClick()
        compose.onNodeWithContentDescription("返回").performScrollTo().performClick()
        failure = null
        compose.runOnIdle { repository.refresh() }
        waitFor("已更新，新增 25 条视频")
        compose.onNodeWithText("28").assertExists()
        compose.onNode(settings).performClick()
        compose.onNodeWithText("数据同步").assertExists()
        compose.onNodeWithText("已更新，新增", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("返回首页").performClick()
        action("检查更新").performClick()
        compose.waitUntil(10000) { !repository.state.value.busy }
        compose.onNodeWithText("已更新，新增", substring = true).assertDoesNotExist()
        assertEquals(0, repository.state.value.added)
    }

    @Test fun manualBothRoutesAndBack() {
        render(withSync = true)
        compose.onNode(settings).performClick()
        waitFor("未部署列表服务")
        action("启动时检查视频库").performClick()
        action("启动时检查视频库").assertIsOff()
        failure = Problem.NETWORK
        val retry = compose.onNodeWithText("重试 · 立即同步")
        retry.performTouchInput { doubleClick() }
        compose.waitUntil(8000) { requests.get() == 2 && repository.state.value.problem == Problem.NETWORK }
        compose.onNodeWithText("同步中…").assertIsNotEnabled()
        action("数据同步").performClick()
        compose.onNodeWithText("同步中…").assertIsNotEnabled()
        gate.complete(Unit)
        waitFor("重试 · 立即同步")
        assertEquals(1, checks.get())
        failure = null
        retry.performClick()
        compose.waitUntil(8000) { requests.get() == 3 && repository.state.value.checked }
        waitFor("重试 · 立即同步")
        assertEquals(2, checks.get())
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        action("启动时检查视频库").assertIsOff()
        waitFor("28 条视频")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("全部").assertIsSelected()
    }

    @Test fun isolationAndLateScopeOnBothPages() {
        render()
        val id = repository.state.value.revision!!.localId
        val dao = fixture.db.sync()
        val position = SyncPosition(id, "family", "g", 1)
        runBlocking {
            dao.write(position)
            dao.log(SyncRecord(localId = id, at = 1000, reason = "测试", summary = "合成记录"))
        }
        compose.onNode(settings).performClick()
        waitFor("合成记录")
        runBlocking { dao.write(position.copy(isolated = true, bindingRevision = 1)) }
        waitFor("授权空间已更改")
        compose.onNodeWithText("合成记录", substring = true).assertDoesNotExist()
        action("数据同步").performClick()
        compose.onNodeWithText("同步记录").assertDoesNotExist()
        runBlocking { dao.write(position.copy(bindingRevision = 2)) }
        compose.onNodeWithTag("sync-content").performScrollToNode(hasText("合成记录"))
        compose.runOnIdle { repository.activate(demo.copy(accountId = 99), false) }
        compose.waitUntilDoesNotExist(hasText("合成记录", substring = true), 5000)
        compose.onNodeWithText("3 条视频", substring = true).assertDoesNotExist()
        compose.runOnIdle { repository.activate(demo, false) }
        compose.waitUntil(5000) { repository.state.value.revision != null }
        compose.onNodeWithContentDescription("返回设置").performClick()
        waitFor("合成记录")
    }

    @Test fun customCountAndKeyboard() {
        render()
        compose.runOnIdle { size = DpSize(320.dp, 640.dp) }
        compose.onNode(settings).performClick()
        for (count in listOf(1, 2, 99)) {
            action("每条播放次数").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("play-count-input"), 5000)
            val input = compose.onNodeWithTag("play-count-input")
            input.performScrollTo().performClick().performTextReplacement("0")
            compose.onNodeWithText("确定").assertIsNotEnabled()
            input.performTextReplacement(count.toString())
            compose.onNodeWithText("确定").assertIsEnabled().assertIsDisplayed()
            input.performImeAction()
            compose.onNodeWithText("确定").performClick()
            compose.waitUntilDoesNotExist(hasTestTag("play-count-input"), 5000)
            assertEquals(count, prefs.playCount.times)
        }
    }

    @Test fun restartWithFailureUsesInlineStatusAndReadRetry() {
        render(restart = true)
        repeat(2) {
            compose.onAllNodes(isDialog()).assertCountEquals(0)
            compose.onNode(settings).performClick()
            waitFor("上次记录 · 列表服务暂不可用")
            compose.onAllNodes(isDialog()).assertCountEquals(0)
            compose.onNodeWithContentDescription("返回首页").performClick()
        }
        compose.runOnIdle { readFailed = true }
        compose.onNode(settings).performClick()
        waitFor("暂用默认值")
        action("启动时检查视频库").assertIsNotEnabled()
        action("重新读取").performClick()
        action("启动时检查视频库").assertIsEnabled()
        compose.runOnIdle { failures = setOf(Preference.SHUFFLE, Preference.COUNT) }
        action("每条播放次数").assert(hasText("3 遍"))
        compose.onNodeWithText("每条播放次数未保存，请重新选择。").performScrollTo().assertIsDisplayed()
        action("随机播放").assertIsOff()
        compose.onNodeWithText("随机播放未保存，请重新选择。").performScrollTo().assertIsDisplayed()
    }

    @Test fun readFailureBlocksOnlyPersistentOrderAndRetryRestoresIt() {
        render()
        val local = repository.state.value
        runBlocking { repository.playlists(local.revision!!, local.session).create("临时测试表", listOf("00", "01")) }
        val order = compose.onNodeWithContentDescription("排序")
        order.performClick()
        compose.onNodeWithText("最近发布").assertIsDisplayed()
        compose.runOnIdle { readFailed = true }
        val hint = hasText("首页排序暂不可用", substring = true)
        compose.waitUntilExactlyOneExists(hint, 5000)
        compose.onNode(hint).assertIsDisplayed().assert(hasText("重新读取", substring = true))
        order.assertIsNotEnabled()
        compose.onNodeWithText("最近发布").assertDoesNotExist()
        compose.onNodeWithText("播放列表").performClick()
        waitFor("临时测试表")
        compose.onNodeWithText("临时测试表").performClick()
        compose.waitUntilDoesNotExist(hint, 5000)
        order.assertIsEnabled().performClick()
        compose.onNodeWithText("最近发布").performClick()
        order.assert(hasText("最近发布"))
        assertEquals(VideoOrder.DOWNLOADED, prefs.order)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNode(hint).assertIsDisplayed()
        compose.onNode(settings).performClick()
        action("重新读取").performClick()
        compose.onNodeWithContentDescription("返回首页").performClick()
        compose.onNode(hint).assertDoesNotExist()
        order.assertIsEnabled().performClick()
        compose.onNodeWithText("点赞最多").performClick()
        order.assert(hasText("点赞最多"))
        assertEquals(VideoOrder.LIKES, prefs.order)
    }
}
