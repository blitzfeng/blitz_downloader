@file:OptIn(ExperimentalTestApi::class, coil.annotation.ExperimentalCoilApi::class)

package com.blitzfeng.blitzwatch

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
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
import androidx.lifecycle.lifecycleScope
import androidx.test.platform.app.InstrumentationRegistry
import coil.disk.DiskCache
import com.blitzfeng.blitzwatch.data.*
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.playback.*
import com.blitzfeng.blitzwatch.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal class CachePlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val fixture = LibraryFixture()
    private val dir = File(app.cacheDir, "p4-test-${UUID.randomUUID()}")
    private var cache = PlaybackCache(app, dir)
    private val images = DiskCache.Builder().directory(File(app.cacheDir, "p4-images-${UUID.randomUUID()}")).build()
    private lateinit var site: PlaybackSite
    private lateinit var library: MediaLibraryRepository
    private var update: Sample? = null
    private lateinit var session: PlaybackSession
    private lateinit var covers: CoverLoader
    private lateinit var revision: HomeRevision
    private lateinit var keys: List<String>
    private var settings by mutableStateOf(WatchSettings(autoHide = false))
    private var size by mutableStateOf(DpSize(360.dp, 800.dp))
    @Volatile private var beforeStorage: suspend () -> Unit = {}
    @Volatile private var rejectStorage = false
    private var carLayout by mutableStateOf(false)
    private var dark by mutableStateOf(true)
    @Volatile private var network = Route.OTHER
    private val totals = ConcurrentHashMap<String, AtomicLong>()
    private val bytes = Traffic { key, pass, next, source, count ->
        totals.computeIfAbsent("${keys.indexOf(key)}-${if (next) 0 else pass}-$source") { AtomicLong() }
            .addAndGet(count.toLong())
    }
    private fun count(i: Int, pass: Int, source: ByteSource = ByteSource.MEDIA) =
        totals["$i-$pass-$source"]?.get() ?: 0L

    private fun ui(block: PlaybackSession.() -> Unit) = compose.runOnUiThread { session.block() }
    private fun waitFor(condition: PlaybackSession.() -> Boolean) {
        try {
            compose.waitUntil(20000) { compose.runOnUiThread { session.condition() } }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError(compose.runOnUiThread {
                "作品=${session.turn?.id} 遍=${session.turn?.pass} 错误=${session.error} 统计=$totals"
            }, e)
        }
    }
    private fun frame(i: Int, pass: Long = 1) = waitFor { turn?.id == "0$i" && turn?.pass == pass && playing && frame }
    private fun coverage(i: Int) = cache.coverage(keys[i], site.movies[i].size)!!
    private fun click(text: String) {
        val matcher = hasText(text) and hasClickAction()
        compose.waitUntilExactlyOneExists(matcher, 10000)
        compose.onNode(matcher).performClick()
    }

    private val offlineRoot = File(app.noBackupFilesDir, "p61-${UUID.randomUUID()}")
    private val downloads = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var repository: OfflineRepository

    private fun render(
        sizes: List<Int>, copies: LocalCopies? = NoCopies, pictures: Boolean = false,
        filterDemo: Boolean = false, patternWidth: Int? = null,
    ) {
        site = PlaybackSite(sizes = sizes, patternWidth = patternWidth)
        val art = if (pictures) sizes.indices.map { landscape(it) }.associateBy { it.reference() } else emptyMap()
        val sample = Sample(sizes.size, cover = false, title = "短片", movies = site.movies,
            pictures = art.keys.toList(), filterDemo = filterDemo)
        runBlocking {
            fixture.apply(sample, site.scope)
            revision = fixture.dao.find(site.scope)!!.revision
            keys = sizes.indices.map { videoKey(site.scope, fixture.db.film(revision, "0$it")!!.asset) }
        }
        showHome(copies, art)
    }

    private fun showHome(copies: LocalCopies?, art: Map<Cover, ByteArray>) {
        compose.runOnUiThread {
            val owner = compose.activity.lifecycleScope
            library = MediaLibraryRepository(owner, { fixture.db }, {
                val catalog = checkNotNull(update) { "未安排刷新" }.decode()
                LibraryRequest(site.scope, catalog, { error("合成库") }) { it() }
            }) { false }
            val connection = ConnectionEditor(owner, site.cloud, library::activate)
            covers = CoverLoader(owner, { images }) { _, cover -> art[cover] ?: landscape(1) }
            if (copies == null) repository = OfflineRepository(downloads, { fixture.db }, library.state, cache,
                offlineRoot, { network != Route.NONE }, site.cloud::video)
            session = PlaybackSession(app, owner, library, site.cloud::video,
                { network != Route.NONE }, { settings }, cache, { network }, bytes, copies ?: repository) { {} }
            val activity = compose.activity
            activity.setContent {
                if (copies == null) activity.WatchSystemBars(dark || session.active)
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size) then
                    DeviceConfigurationOverride.FontScale(if (size.width == 320.dp) 1.4f else 1f)) {
                    WatchTheme(dark) {
                        Surface(Modifier.fillMaxSize(), color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
                            WatchNavigation(WatchState(settings), DisplayMode(carLayout, dark), {}, {}, false, {}, {}, {},
                                modifier = if (copies == null && size.width <= 360.dp) Modifier.systemBarsPadding() else Modifier,
                                connection = connection, library = library, covers = covers, playback = session,
                                onCount = { settings = settings.copy(playCount = it) },
                                persistQuota = {
                                    beforeStorage()
                                    if (rejectStorage) throw java.io.IOException()
                                    settings = settings.copy(offlineQuota = it)
                                    repository.adjustQuota(it)
                                },
                                persistLimit = {
                                    beforeStorage()
                                    if (rejectStorage) throw java.io.IOException()
                                    settings = settings.copy(cacheLimit = it)
                                })
                        }
                    }
                }
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("home-grid"), 15000)
    }

    @After fun close() {
        if (::session.isInitialized) {
            ui { close() }
            runBlocking { session.flush() }
        }
        runBlocking { downloads.coroutineContext.job.cancelAndJoin() }
        offlineRoot.deleteRecursively()
        fixture.close()
        if (::site.isInitialized) site.close()
        cache.release()
        images.clear()
    }

    private fun screenshot(name: String, sheet: Boolean = false) {
        if (InstrumentationRegistry.getArguments().getString("p4Screens") != "true") return
        compose.waitForIdle()
        Thread.sleep(450)
        val bitmap = if (sheet) instrumentation.uiAutomation.takeScreenshot()
            else compose.onRoot().captureToImage().asAndroidBitmap()
        File(app.cacheDir, "p4-$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun report(text: String) {
        android.util.Log.i("WatchP4", text)
    }

    @Test fun filteredPlaylistDeletionPreservesOriginalAndOfflineBytes() {
        render(listOf(0, 17000, 18000, 19000), null, filterDemo = true)
        val lists = library.playlists(revision, library.state.value.session)
        download(3)
        fun copy() = runBlocking { repository.find(revision, "03")!!.file }
        fun original(): ByteArray {
            val link = runBlocking { site.cloud.video(revision, fixture.db.film(revision, "03")!!.asset) }
            return link.request(0, link.size - 1).execute().use {
                assertEquals(206, it.code)
                it.body!!.bytes()
            }
        }
        val file = copy()
        val bytes = original()
        assertArrayEquals(site.clips[3], bytes)
        assertArrayEquals(bytes, file.readBytes())
        click("作者")
        val author = hasAnyAncestor(hasTestTag("filter-panel")) and hasText("远山") and hasClickAction()
        compose.waitUntilExactlyOneExists(author, 10000)
        compose.onNode(author).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("result-count") and hasText("1"), 10000)
        click("播放列表")
        click("新建播放列表")
        compose.waitUntilExactlyOneExists(hasTestTag("playlist-name"), 10000)
        compose.onNodeWithTag("playlist-name").performTextReplacement("保留样片")
        click("加入全部筛选结果（1 条）")
        click("创建")
        fun order() = runBlocking {
            val current = lists.observe().first().single()
            lists.members(current.playlistId, current.revision).map { it.videoId }
        }
        compose.waitUntilExactlyOneExists(hasText("播放全部"), 10000)
        assertEquals(listOf("03"), order())
        click("管理")
        click("添加视频")
        compose.waitUntilExactlyOneExists(hasTestTag("add-02"), 10000)
        compose.onNodeWithTag("add-01").performClick()
        compose.onNodeWithTag("add-02").performClick()
        click("加入（2）")
        compose.waitUntilExactlyOneExists(hasTestTag("result-count") and hasText("3"), 10000)
        assertEquals(listOf("03", "02", "01"), order())
        click("管理")
        click("排序 / 移除")
        compose.waitUntilExactlyOneExists(hasTestTag("remove-01"), 10000)
        compose.onNodeWithContentDescription("上移第2项").performClick()
        compose.onNodeWithTag("remove-01").performClick()
        click("保存顺序")
        compose.waitUntilExactlyOneExists(hasText("撤销移除"), 10000)
        assertEquals(listOf("02", "03"), order())
        click("删除列表")
        compose.onNodeWithText("删除将同步到其他设备，服务器确认后可在 30 天内恢复。待同步期间不计时，网盘原件和本机文件保留。").assertIsDisplayed()
        click("确认删除")
        compose.waitUntilExactlyOneExists(hasText("回收站"), 10000)
        runBlocking {
            assertTrue(fixture.db.playlists().active(revision.localId).isEmpty())
            val trashed = lists.observe().first().single()
            assertTrue(trashed.deleted)
            assertEquals("保留样片", trashed.name)
        }
        assertEquals(file, copy())
        assertArrayEquals(bytes, file.readBytes())
        assertArrayEquals(bytes, original())
    }

    @Test fun secondPassAtEightSecondsSurvivesPlaylistAndCountChange() {
        render(listOf(0, -1, 18000))
        val lists = library.playlists(revision, library.state.value.session)
        val a = runBlocking {
            lists.create("乙表", listOf("02"))
            lists.create("甲表", listOf("01", "00"))
        }
        fun back() = compose.onNodeWithContentDescription("返回首页").performClick()
        fun saved() = runBlocking {
            session.flush()
            fixture.db.viewing().point(revision.localId, "playlist/$a")!!
        }
        click("播放列表")
        click("甲表")
        click("短片1")
        frame(1, 2)
        ui {
            assertEquals(PlayCount(3), settings.playCount)
            assertEquals(9000L, player!!.duration)
            toggle()
            assertTrue(seek(input, 8000))
        }
        back()
        compose.waitUntilExactlyOneExists(hasTestTag("playlist-resume"), 10000)
        val first = saved()
        assertEquals("01", first.videoId)
        assertEquals(2L, first.pass)
        assertEquals(8000L, first.positionMs)
        click("播放列表")
        click("乙表")
        click("短片2")
        frame(2)
        ui { toggle() }
        compose.onNodeWithContentDescription("每条播放次数，3 遍").performClick()
        click("1 遍")
        click("确定")
        compose.waitUntilExactlyOneExists(hasContentDescription("每条播放次数，1 遍"), 10000)
        back()
        click("播放列表")
        click("甲表")
        compose.waitUntilExactlyOneExists(hasTestTag("playlist-resume"), 10000)
        assertEquals(first, saved())
        compose.onNodeWithTag("playlist-resume").performClick()
        frame(1, 2)
        ui {
            assertEquals(PlayCount(1), settings.playCount)
            assertTrue(player!!.currentPosition in 8000L until 9000L)
            report("A37 pass=2 position=${player!!.currentPosition} duration=${player!!.duration}")
        }
        waitFor { turn?.id != "01" || turn?.pass != 2L || player!!.currentPosition >= 8700L }
        ui {
            assertEquals("01", turn!!.id)
            assertEquals(2L, turn!!.pass)
            report("A37 ending=${player!!.currentPosition}")
        }
        waitFor { turn?.id != "01" || turn?.pass != 2L }
        frame(0)
        ui { assertEquals(1L, turn!!.pass) }
    }

    @Test fun fitAndCrop16by9() = checkPattern(320)
    @Test fun fitAndCrop21by9() = checkPattern(420)

    // 3 秒无声 AVC 合成片，高 180，左右各 4 像素红边，中心 48×48 绿块，余下浅灰。
    // 直接测合成后的屏幕像素，避免只验证播放器声明的比例或 Compose 的布局框。
    private fun checkPattern(width: Int) {
        size = DpSize(960.dp, 600.dp)
        carLayout = true
        settings = settings.copy(autoHide = true, playCount = PlayCount.unlimited)
        render(listOf(0), patternWidth = width)
        click("短片0")
        frame(0)
        ui {
            assertEquals(width, player!!.videoSize.width)
            assertEquals(180, player!!.videoSize.height)
        }
        fun measure(fill: Boolean) {
            // 让真实控件自然隐藏，避免底部遮罩和进度条挡住测量区域。
            compose.waitUntilDoesNotExist(hasContentDescription("返回首页"), 10000)
            waitFor { playing && frame }
            val image = compose.onNodeWithTag("playback").captureToImage().asAndroidBitmap()
                .copy(Bitmap.Config.ARGB_8888, false)
            val w = image.width
            val h = image.height
            val x = w / 2
            val y = h / 2
            fun green(pixel: Int) = Color.green(pixel) > 2 * maxOf(Color.blue(pixel), Color.red(pixel)) &&
                Color.green(pixel) > 80
            fun red(pixel: Int) = Color.red(pixel) > 2 * maxOf(Color.blue(pixel), Color.green(pixel)) &&
                Color.red(pixel) > 80
            val horizontal = (0 until w).filter { green(image.getPixel(it, y)) }
            val vertical = (0 until h).filter { green(image.getPixel(x, it)) }
            val left = (0 until x).count { red(image.getPixel(it, y)) }
            val right = (x until w).count { red(image.getPixel(it, y)) }
            report("A14 src=$width fill=$fill canvas=${w}x$h square=${horizontal.size}x${vertical.size} edges=$left,$right")
            val scale = if (fill) h / 180f else w.toFloat() / width
            // 允许像素取整、色度抽样与插值造成的两侧各约 1 像素误差。
            assertEquals(48 * scale, horizontal.size.toFloat(), 2f)
            assertEquals(48 * scale, vertical.size.toFloat(), 2f)
            assertEquals(x.toFloat(), (horizontal.first() + horizontal.last()) / 2f, 1.5f)
            assertEquals(y.toFloat(), (vertical.first() + vertical.last()) / 2f, 1.5f)
            if (fill) {
                assertEquals(0, left + right)
            } else {
                assertEquals(4 * scale, left.toFloat(), 2f)
                assertEquals(4 * scale, right.toFloat(), 2f)
            }
        }
        measure(false)
        compose.onNodeWithTag("playback-canvas").performClick()
        click("完整")
        compose.waitUntilExactlyOneExists(hasText("填充"), 10000)
        measure(true)
        compose.onNodeWithTag("playback-canvas").performClick()
        click("填充")
        compose.waitUntilExactlyOneExists(hasText("完整"), 10000)
        measure(false)
    }

    @Test fun countChangesAndNewItemsKeepActiveQueue() {
        settings = settings.copy(playCount = PlayCount(5))
        render(listOf(0, 17000, 18000))
        network = Route.NONE
        repeat(3) { seed(it) }
        click("短片2")
        frame(2, 3)
        fun changeCount(n: Int) {
            ui {
                toggle()
                assertTrue(seek(input, 800))
                settings = settings.copy(playCount = PlayCount(n))
            }
            compose.waitForIdle()
            ui {
                assertEquals(800L, player!!.currentPosition)
                assertFalse(wantsPlay)
                toggle()
            }
        }
        changeCount(1)
        frame(2, 3)
        update = Sample(28, 2, title = "短片", cover = false, movies = site.movies)
        ui { library.refresh() }
        compose.waitUntil(5000) { library.state.value.count == 28 }
        compose.onNodeWithText("已更新，新增 25 条视频").assertDoesNotExist()
        ui {
            assertEquals(listOf("02", "01", "00"), round!!.ids)
            assertTrue(playing)
            assertEquals(3L, turn!!.pass)
        }
        frame(1)
        waitFor { turn?.id != "01" || turn?.pass != 1L }
        ui { assertEquals("00", turn?.id); settings = settings.copy(playCount = PlayCount(3)) }
        frame(0)
        changeCount(5)
        for (pass in 1L..5L) frame(0, pass)
        waitFor { ended }
        assertTrue(site.paths.isEmpty())
        compose.onNodeWithContentDescription("返回首页").performClick()
        compose.waitUntilExactlyOneExists(hasText("已更新，新增 25 条视频"), 5000)
        runBlocking {
            session.flush()
            assertEquals(listOf("00", "01", "02"), fixture.db.viewing().history(revision.localId).first().map { it.videoId })
        }
    }

    @Test fun playlistOutageKeepsMediaAndReplaysEdit() {
        val endpoint = PlaylistLoopback()
        endpoint.requireServer()
        settings = settings.copy(playCount = PlayCount.unlimited)
        render(listOf(16000, 17000), null)
        val local = revision.localId
        val lists = library.playlists(revision, library.state.value.session)
        suspend fun sync(db: WatchDatabase, id: String, user: String, account: Long) {
            val api = PlaylistApi(endpoint.client, Session(endpoint.site, account, user), "demo")
            PlaylistSync(db, id, PlaylistSession(api) { it() }, { true }).run()
        }
        fun send() = runBlocking { sync(fixture.db, local, "phone", 10) }
        send()
        val key = runBlocking { lists.create(UUID.randomUUID().toString(), listOf("01")) }
        try {
            endpoint.control("offline")
            val error = runCatching { send() }.exceptionOrNull()
            assertEquals(SyncIssue.NETWORK, (error as? SyncFailure)?.issue)
            assertEquals(1, runBlocking { fixture.db.playlists().pending(local).size })
            click("短片1")
            frame(1)
            ui { toggle() }
            assertEquals(1, site.paths.size)
            download(0)
            assertNotNull(runBlocking { repository.find(revision, "00") })
        } finally {
            endpoint.control("online")
        }
        runBlocking {
            session.flush()
            val point = fixture.db.viewing().point(local)!!
            assertEquals("01", point.videoId)
            sync(fixture.db, local, "phone", 10)
            assertTrue(fixture.db.playlists().pending(local).isEmpty())
            assertEquals(point, fixture.db.viewing().point(local))
            assertNotNull(repository.find(revision, "00"))
            LibraryFixture().use { other ->
                val id = other.apply(Sample(2), demo.copy(accountId = 11)).library.localId
                sync(other.db, id, "car", 11)
                assertEquals(listOf("01"), other.db.playlists().items(id, key).map { it.videoId })
                assertTrue(other.db.offline().files(id).isEmpty())
                assertNull(other.db.viewing().point(id))
                assertNull(other.db.viewing().last(id))
            }
        }
    }

    @Test fun offlineGrid3000() = offlineGrid(3000)
    @Test fun offlineGrid5000() = offlineGrid(5000)
    @Test fun offlineGrid10000() = offlineGrid(10000)

    // 模拟重复内容的不同作品。末项使用不同的完整缓存，防止只切换标题也通过。
    private fun offlineGrid(n: Int) {
        site = PlaybackSite(sizes = listOf(17000, 0))
        network = Route.NONE
        val sample = Sample(n, title = "短片", cover = false,
            movies = site.movies, movie = site.movies.last())
        runBlocking {
            revision = fixture.apply(sample, site.scope).library.revision
            keys = site.movies.indices.map { videoKey(site.scope, fixture.db.film(revision, "0$it")!!.asset) }
        }
        seed(0)
        seed(1)
        val first = (6 until n step 7).maxOf { it.toString() }
        val start = SystemClock.elapsedRealtime()
        fixture.reopen()
        showHome(NoCopies, emptyMap())
        val title = "短片$first"
        compose.waitUntilExactlyOneExists(hasText(title), 15000)
        compose.onNodeWithText(title).assertIsDisplayed()
        val visible = SystemClock.elapsedRealtime()
        compose.onNodeWithText("短片0").assertDoesNotExist()
        click(title)
        frame(first.toInt())
        val played = SystemClock.elapsedRealtime()
        ui {
            assertEquals(n, queueSize)
            assertEquals("00", round!!.ids.last())
            assertEquals(n, round!!.ids.toSet().size)
        }
        compose.onNodeWithContentDescription("列表").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("queue-list"), 5000)
        compose.onNodeWithTag("queue-list").performScrollToIndex(n - 1)
        compose.waitUntilExactlyOneExists(hasTestTag("queue-00") and isEnabled(), 5000)
        val last = SystemClock.elapsedRealtime()
        compose.onNodeWithTag("queue-00").assertIsDisplayed().performClick()
        frame(0)
        val end = SystemClock.elapsedRealtime()
        assertTrue(count(0, 1, ByteSource.CACHE) > 0)
        assertTrue(site.paths.isEmpty() && site.ranges.isEmpty())
        instrumentation.sendStatus(2, android.os.Bundle().apply {
            putString("stream", "P83 n=$n bytes=${sample.bytes.size} first=0$first visibleMs=${visible-start} " +
                "playMs=${played-visible} queueMs=${last-played} lastMs=${end-last}")
        })
    }

    @Test fun isolationDropsOfflineDrafts() {
        render(listOf(0, 16000, 17000), null, pictures = true)
        network = Route.NONE
        val lists = library.playlists(revision, library.state.value.session)
        val key = runBlocking { lists.create("隔离来源", listOf("01")) }
        val isolated = SyncPosition(revision.localId, "family", "g", 0, isolated = true, bindingRevision = 1)
        compose.onNodeWithTag("navigation-Offline").performClick()
        click("添加视频")
        click("来源 · 全部短视频 ▾")
        click("隔离来源")
        click("全选")
        compose.waitUntilExactlyOneExists(hasText("下载 1 条", substring = true), 5000)
        runBlocking { fixture.db.sync().write(isolated) }
        compose.waitUntilExactlyOneExists(hasText("来源 · 全部短视频 ▾"), 5000)
        compose.onAllNodesWithText("隔离来源", substring = true).assertCountEquals(0)
        compose.onNodeWithContentDescription("返回离线页").performClick()
        runBlocking { fixture.db.sync().write(isolated.copy(isolated = false)) }
        click("下载任务")
        click("自动离线")
        click("隔离来源")
        runBlocking { fixture.db.sync().write(isolated.copy(bindingRevision = 2)) }
        compose.waitUntilExactlyOneExists(hasText("下载任务"), 5000)
        compose.onAllNodesWithText("隔离来源").assertCountEquals(0)
        assertFalse(runBlocking { fixture.db.playlists().find(revision.localId, key)!!.autoOffline })
        assertTrue(repository.state.value.tasks.isEmpty())
    }

    @Test fun threePassesOfflineReopenClearAndRetry() {
        render(listOf(0))
        click("短片0")
        frame(0)
        compose.waitUntil(5000) { coverage(0).complete }
        network = Route.NONE
        frame(0, 2)
        frame(0, 3)
        waitFor { ended }
        val length = site.movies.single().size
        assertEquals(listOf(length, 0, 0), (1..3).map { count(0, it) })
        assertEquals(length, site.sent.sumOf { it.second })
        assertEquals(length, site.bodies.sumOf { it.second })
        assertEquals(1, site.paths.size)
        report("三遍 $totals 站点=${site.sent} 正文=${site.bodies} 区间=${coverage(0).ranges}")
        compose.onNodeWithContentDescription("返回首页").performClick()
        click("短片0")
        frame(0)
        ui { toggle() }
        assertTrue(count(0, 1, ByteSource.CACHE) >= length)
        report("断网重建 $totals")
        compose.onNodeWithContentDescription("更多操作").performClick()
        click("视频详情")
        compose.waitUntilExactlyOneExists(hasText("完整缓存"), 5000)
        screenshot("phone-detail", true)
        compose.onNodeWithContentDescription("关闭视频详情").performClick()
        compose.onNodeWithContentDescription("更多操作").performClick()
        click("清理播放缓存")
        click("确认清理")
        compose.waitUntilExactlyOneExists(hasText("知道了"), 5000)
        screenshot("pending", true)
        assertEquals(length, cache.space().pending)
        click("知道了")
        ui { toggle() }
        frame(0)
        compose.onNodeWithContentDescription("返回首页").performClick()
        compose.waitUntil(5000) { cache.space().used == 0L }
        assertEquals(0L, cache.space().pending)
        runBlocking {
            session.flush()
            assertEquals("00", fixture.db.viewing().point(revision.localId)?.videoId)
            assertEquals(1, library.viewing.watchedCount(revision.localId).first())
        }
        click("短片0")
        waitFor { error == PlaybackError.OFFLINE }
        compose.onNodeWithText("播放已离线视频").assertIsNotEnabled()
        screenshot("offline")
        assertEquals(1, site.paths.size)
        network = Route.OTHER
        click("重试")
        frame(0)
        assertEquals(2, site.paths.size)
    }

    private fun seed(i: Int, length: Int = site.clips[i].size) {
        assertTrue(cache.write(keys[i], site.movies[i].size, cache.epoch, 0, 0, site.clips[i], length))
    }

    private fun download(index: Int) {
        val id = "0$index"
        val access = Access(revision, library.state.value.session)
        runBlocking { repository.command(access, id, OfflineCommand.DOWNLOAD).join() }
        compose.waitUntil(15000) { id in repository.state.value.files }
    }

    private fun replaceCatalog(sample: Sample) {
        runBlocking { fixture.apply(sample, site.scope) }
        ui { library.activate(site.scope, false) }
        compose.waitUntil(10000) { repository.state.value.access?.revision?.sequence == sample.sequence.toLong() }
        revision = library.state.value.revision!!
    }

    private fun interruptStream() {
        network = Route.NONE
        ui {
            playerFailed(player!!, turn!!, androidx.media3.common.PlaybackException(null,
                StreamFailure(Problem.NETWORK), androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        }
    }

    @Test fun offlineManagementPlaybackAndRelease() {
        render(listOf(0, 16000, 17000, 18000), null, pictures = true)
        network = Route.NONE
        for (i in 0..3) { seed(i); download(i) }
        cache.adjust(clear = true)
        compose.onNodeWithTag("navigation-Offline").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("offline-grid"), 5000)
        click("短片2")
        frame(2)
        ui {
            assertEquals(OFFLINE_SOURCE, round!!.source)
            assertEquals(1, turn!!.index)
            assertTrue(usingCopy)
            settings = settings.copy(loop = true, shuffle = true)
            modes()
            assertTrue(round!!.shuffled)
        }
        compose.onNodeWithContentDescription("返回首页").performClick()
        runBlocking {
            session.flush()
            val point = fixture.db.viewing().point(revision.localId)!!
            assertEquals(OFFLINE_SOURCE, point.source)
            assertTrue(fixture.db.round(point)!!.shuffled)
        }
        compose.waitUntilExactlyOneExists(hasTestTag("offline-grid"), 5000)
        network = Route.OTHER
        compose.onNodeWithTag("resume").performClick()
        frame(2)
        val state = repository.state.value
        val copy = runBlocking { repository.find(revision, "02")!! }
        runBlocking {
            repository.manage(state.access!!, listOf(state.files.getValue("02"), state.files.getValue("01")), emptySet(), false)
        }
        compose.waitUntil(5000) { repository.usage().pending > 0 }
        assertTrue(copy.file.exists())
        ui { jump("01") }
        waitFor { frame && playing && turn?.id in setOf("00", "03") }
        compose.waitUntil(5000) { !copy.file.exists() }
        assertTrue(site.paths.isEmpty())
        assertEquals(0L, repository.usage().pending)
    }

    @Test fun narrowOfflineAnchorAndNewVersion() {
        render(listOf(0, 16000, 17000, 18000, 19000, 20000), null)
        network = Route.NONE
        for (i in 0..5) { seed(i); download(i) }
        cache.adjust(clear = true)
        replaceCatalog(Sample(6, 2, title = "短片", cover = false,
            movies = listOf(site.movies[1]) + site.movies.drop(1)))
        ui { carLayout = true; size = DpSize(320.dp, 640.dp) }
        compose.onNodeWithTag("navigation-Offline").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("offline-grid"), 5000)
        compose.onNodeWithTag("offline-grid").performScrollToKey("00")
        compose.onNodeWithText("有新版", substring = true).assertIsDisplayed()
        screenshot("p62-update")
        click("短片0")
        frame(0)
        compose.onNodeWithContentDescription("返回首页").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("offline-grid"), 5000)
        compose.onNodeWithText("有新版", substring = true).assertIsDisplayed()
        compose.onNodeWithText("下载任务").assertIsDisplayed()
        assertTrue(site.paths.isEmpty())
        click("管理")
        click("全选")
        click("更新 1 条")
        compose.waitUntil(5000) { repository.state.value.files.size == 6 && repository.state.value.tasks["00"]?.status == DownloadStatus.WAITING }
    }

    @Test fun automaticReplacementInvalidatesSelectionAndOpenConfirmation() {
        render(listOf(16000, 17000), null)
        network = Route.NONE
        for (i in 0..1) { seed(i); download(i) }
        // 交换两条原件，自动更新可以直接命中另一条已完整缓存的内容。
        replaceCatalog(Sample(2, 2, title = "短片", cover = false, movies = site.movies.reversed()))
        val lists = library.playlists(revision, library.state.value.session)
        val original = repository.state.value.files
        fun replace(id: String) {
            runBlocking { lists.create("自动$id", listOf(id), true) }
            compose.waitUntil(10000) {
                repository.state.value.files[id]?.let { it.token != original.getValue(id).token } == true
            }
        }
        compose.onNodeWithTag("navigation-Offline").performClick()
        click("管理")
        click("全选")
        compose.onNodeWithText("取消全选").assertExists()
        replace("00")
        compose.waitUntilExactlyOneExists(hasText("移除 1 条 · ${capacity(original.getValue("01").asset.size)}"), 5000)
        compose.onNodeWithText("短片0").assertIsOff()
        compose.onNodeWithText("短片1").assertIsOn()
        click("全选")
        compose.onNodeWithText("移除 2 条", substring = true).performClick()
        compose.onNodeWithText("确认移除").assertExists()
        replace("01")
        compose.waitUntilExactlyOneExists(hasText("重新核对"), 5000)
        compose.onNodeWithText("确认移除").assertDoesNotExist()
        click("重新核对")
        compose.onNodeWithText("短片0").assertIsOn()
        compose.onNodeWithText("短片1").assertIsOff()
        compose.onNodeWithText("全选").assertExists()
        compose.onNodeWithText("移除 1 条", substring = true).assertIsEnabled()
        val dao = fixture.db.offline()
        runBlocking {
            assertEquals(2, dao.files(revision.localId).size)
            assertTrue(dao.excluded(revision.localId).isEmpty())
        }
        assertTrue(site.paths.isEmpty())
    }

    @Test fun managementScreens() {
        render(listOf(0, 16000, 17000, 18000, 19000, 20000), null, pictures = true)
        network = Route.NONE
        compose.onNodeWithTag("navigation-Offline").performClick()
        compose.waitUntilExactlyOneExists(hasText("暂无离线视频", substring = true), 5000)
        screenshot("p62-empty")
        for (i in 0..3) { seed(i); download(i) }
        val lists = library.playlists(revision, library.state.value.session)
        runBlocking { lists.create("周末短片", listOf("04", "05")) }
        compose.waitUntilExactlyOneExists(hasText("短片3"), 5000)
        for ((w, h) in listOf(360 to 800, 720 to 1100, 1024 to 600, 320 to 640)) {
            for (night in listOf(true, false)) {
                ui { carLayout = w != 360; size = DpSize(w.dp, h.dp); dark = night }
                compose.onNodeWithText("添加视频").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                compose.onNodeWithText("下载任务").assertIsDisplayed()
                screenshot("p62-grid-$w-" + if (night) "dark" else "light")
            }
        }
        ui { size = DpSize(720.dp, 1100.dp); dark = true }
        click("管理")
        click("选中 30 天未播放")
        compose.waitForIdle()
        compose.onNodeWithText("移除 0 条", substring = true).assertIsNotEnabled()
        click("全选")
        screenshot("p62-manage")
        compose.onNodeWithText("移除 4 条", substring = true).performClick()
        screenshot("p62-confirm", true)
        click("返回")
        assertEquals(4, repository.state.value.files.size)
        compose.onNodeWithContentDescription("返回离线页").performClick()
        click("短片3")
        frame(3)
        ui { assertTrue(usingCopy) }
        compose.onNodeWithContentDescription("返回首页").performClick()
        ui { carLayout = false; size = DpSize(360.dp, 800.dp); dark = false }
        click("添加视频")
        click("来源 · 全部短视频 ▾")
        click("周末短片")
        click("全选")
        screenshot("p62-add")
        compose.onNodeWithText("下载 2 条", substring = true).performClick()
        compose.waitUntil(10000) { repository.state.value.tasks.values.count { it.status == DownloadStatus.WAITING } == 2 }
        click("全部暂停")
        compose.waitUntil(5000) { repository.state.value.tasks.values.count { it.status == DownloadStatus.PAUSED } == 2 }
        screenshot("p62-tasks")
        click("自动离线")
        click("周末短片")
        screenshot("p62-auto")
        compose.onNodeWithContentDescription("返回下载任务").performClick()
        compose.waitUntilExactlyOneExists(hasText("全部继续"), 5000)
        compose.onNodeWithText("下载任务").assertIsDisplayed()
        compose.onNodeWithText("全部继续").assertIsEnabled()
        assertFalse(runBlocking { repository.lists(repository.state.value.access!!).single().autoOffline })
        click("自动离线")
        click("周末短片")
        click("保存")
        compose.waitUntilExactlyOneExists(hasText("已保存本机自动离线设置"), 5000)
        compose.onAllNodesWithText("取消下载").onFirst().performClick()
        screenshot("p62-cancel", true)
        click("返回")
        assertEquals(2, repository.state.value.tasks.size)
        compose.onAllNodesWithText("取消下载").onFirst().performClick()
        click("确认取消")
        compose.waitUntil(5000) { repository.state.value.tasks.size == 1 }
        compose.onNodeWithContentDescription("返回离线页").performClick()
        click("空间管理")
        compose.waitUntilExactlyOneExists(hasText("离线视频配额"), 5000)
        screenshot("p62-space")
        compose.onNodeWithContentDescription("返回离线页").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("offline-grid"), 5000)
        compose.onNodeWithText("添加视频").assertIsDisplayed()
        assertEquals(4, repository.state.value.files.size)
        assertEquals(1, repository.state.value.tasks.size)
        click("空间管理")
        compose.waitUntilExactlyOneExists(hasText("离线视频配额"), 5000)
        compose.onNodeWithText("离线视频配额").performScrollTo().performClick()
        val input = compose.onNode(hasSetTextAction())
        input.performClick().performTextReplacement("0")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        input.performTextReplacement("2")
        screenshot("p62-quota", true)
        click("保存")
        compose.waitUntil(5000) { cache.offlineLimit() == 2 * GB }
        assertTrue(site.paths.isEmpty())
    }

    @Test fun offlineLayoutsAndCarEditor() {
        render(listOf(0, 16000, 17000, 18000, 19000, 20000), null, pictures = true)
        seed(5)
        seed(2)
        network = Route.NONE
        download(5)
        download(2)
        click("短片5")
        frame(5)
        screenshot("player", true)
        compose.onNodeWithContentDescription("返回首页").performClick()
        for ((w, h) in listOf(360 to 800, 720 to 1100, 1024 to 600, 320 to 640)) {
            for (night in listOf(true, false)) {
                ui { carLayout = w != 360; size = DpSize(w.dp, h.dp); dark = night }
                compose.waitUntilExactlyOneExists(hasText("短片5"), 10000)
                compose.onNodeWithText("短片5").assertIsDisplayed()
                screenshot("home-$w-" + if (night) "dark" else "light")
            }
        }
        compose.onNodeWithText("短片5").performTouchInput { longClick() }
        compose.waitUntilExactlyOneExists(hasText("移除离线副本"), 10000)
        screenshot("large-copy", true)
        click("移除离线副本")
        screenshot("remove", true)
        click("返回")
        click("关闭")
        ui { size = DpSize(720.dp, 1100.dp); dark = true }
        click("播放列表")
        click("新建列表")
        compose.waitUntilExactlyOneExists(hasTestTag("playlist-name"), 5000)
        compose.onNodeWithTag("playlist-name").performTextReplacement("一路风景")
        click("本机自动离线")
        screenshot("car-create", true)
        click("创建")
        compose.waitUntilExactlyOneExists(hasText("播放全部"), 10000)
        click("管理")
        compose.waitUntilExactlyOneExists(hasText("本机自动离线"), 10000)
        screenshot("car-auto", true)
        click("本机自动离线")
        click("保存自动离线设置")
        compose.waitUntilDoesNotExist(hasText("保存自动离线设置"), 5000)
        val lists = library.playlists(revision, library.state.value.session)
        assertFalse(runBlocking { lists.observe().first().single().autoOffline })
        compose.onNodeWithContentDescription("关闭管理播放列表").performClick()
        click("设置")
        compose.onNodeWithText("离线与缓存").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("播放缓存上限"), 8000)
        screenshot("car-space")
        ui { size = DpSize(360.dp, 800.dp); carLayout = false; dark = false }
        screenshot("phone-space")
        compose.onNodeWithText("清理封面缓存").performScrollTo().performClick()
        click("确认清理")
        compose.waitUntil(5000) { images.size == 0L }
        assertTrue(coverage(5).complete)
        assertEquals(2, repository.state.value.files.size)
    }

    @Test fun lazyOfflineProbeAndCancel() {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val blocked = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val local = object : LocalCopies {
            override suspend fun ids(revision: HomeRevision) = listOf("01", "02", "03")
            override suspend fun find(revision: HomeRevision, id: String): LocalCopy? {
                if (id == "00") return null
                calls.add(id)
                if (!blocked.isCompleted) {
                    try {
                        blocked.complete(Unit)
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
                if (id != "02") return null
                val film = fixture.db.film(revision, id)!!
                offlineRoot.mkdirs()
                return LocalCopy(film, File(offlineRoot, "probe.mp4").apply { writeBytes(site.clips[2]) })
            }
        }
        network = Route.NONE
        render(listOf(0, 16000, 17000, 18000), local)
        val lists = library.playlists(revision, library.state.value.session)
        runBlocking { lists.create("空队列", listOf("00")) }
        click("播放列表")
        click("空队列")
        click("播放全部")
        waitFor { error == PlaybackError.OFFLINE && checkingCopies && blocked.isCompleted }
        compose.onNodeWithText("播放已离线视频").assertIsNotEnabled()
        click("重试")
        waitFor { cancelled.isCompleted && !checkingCopies && offlineIds == listOf("02", "03") }
        assertEquals(listOf("01", "01", "02"), calls.toList())
        click("播放已离线视频")
        frame(2)
        assertEquals(listOf("01", "01", "02", "02"), calls.toList())
    }

    @Test fun interruptedThenIndependentNext() {
        settings = settings.copy(playCount = PlayCount.unlimited)
        render(listOf(16000, 17000), null)
        download(0)
        cache.adjust(0, clear = true)
        click("短片1")
        frame(1)
        waitFor { position >= 350 }
        interruptStream()
        frame(0)
        ui { assertTrue(usingCopy); assertEquals(1L, turn?.pass) }
        assertFalse(coverage(0).complete)
        assertEquals(2, site.paths.size)
    }

    @Test fun sameVersionCopyResumesAtGap() {
        settings = settings.copy(playCount = PlayCount.unlimited)
        render(listOf(-1), null)
        click("短片0")
        frame(0)
        compose.waitUntil(10000) { coverage(0).complete }
        download(0)
        waitFor { position >= 500 }
        val before = compose.runOnUiThread { session.position }
        cache.adjust(clear = true)
        interruptStream()
        waitFor { usingCopy && playing && frame && position >= before }
        assertEquals(1, site.paths.size)
    }

    @Test fun removedCopyAndPlaylistPoint() {
        render(listOf(16000, 17000, 18000), null)
        download(1)
        val lists = library.playlists(revision, library.state.value.session)
        val list = runBlocking { lists.create("旧片", listOf("02", "01")) }
        cache.adjust(clear = true)
        seed(2)
        network = Route.NONE
        replaceCatalog(Sample(1, 2, title = "短片", cover = false, movies = site.movies))
        click("播放列表")
        click("旧片")
        click("播放全部")
        frame(1)
        ui { assertTrue(usingCopy); toggle() }
        runBlocking {
            session.flush()
            val dao = fixture.db.viewing()
            val point = dao.point(revision.localId)!!
            assertEquals("01", point.videoId)
            assertEquals(site.movies[1].sha256, point.sha256)
            assertEquals("01", dao.point(revision.localId, "playlist/$list")!!.videoId)
            assertEquals("01", dao.last(revision.localId)!!.videoId)
        }
        assertEquals(1, site.paths.size)
    }

    @Test fun oldReaderFailedUpdateThenSwapAndCorruption() {
        settings = settings.copy(playCount = PlayCount.unlimited)
        render(listOf(16000, 17000), null)
        download(0)
        val old = runBlocking { repository.find(revision, "00")!! }
        cache.adjust(clear = true)
        replaceCatalog(Sample(2, 2, title = "短片", cover = false, movies = listOf(site.movies[1], site.movies[1])))
        assertTrue("00" in repository.state.value.updates)
        compose.onNodeWithText("短片0").performTouchInput { longClick() }
        screenshot("update", true)
        click("更新")
        compose.waitUntil(10000) { repository.state.value.tasks["00"]?.status == DownloadStatus.FAILED }
        assertTrue(old.file.verified(old.film.asset))
        click("关闭")
        network = Route.NONE
        click("短片0")
        frame(0)
        ui { assertEquals(old.film.asset, film!!.asset); toggle() }
        val target = runBlocking { fixture.db.film(revision, "00")!!.asset }
        assertTrue(cache.write(videoKey(site.scope, target), target.size, cache.epoch, 0, 0, site.clips[1], 17000))
        val state = repository.state.value
        repository.command(state.access!!, "00", OfflineCommand.CONTINUE, state.tasks.getValue("00").token)
        compose.waitUntil(10000) { repository.state.value.files["00"]?.asset == target }
        assertTrue(old.file.exists())
        ui { assertEquals(old.film.asset, film!!.asset) }
        compose.onNodeWithContentDescription("返回首页").performClick()
        compose.waitUntil(5000) { !old.file.exists() }
        cache.adjust(clear = true)
        click("短片0")
        frame(0)
        ui { assertEquals(target, film!!.asset) }
        compose.onNodeWithContentDescription("返回首页").performClick()
        val copy = runBlocking { repository.find(revision, "00")!! }
        copy.file.writeBytes(ByteArray(target.size.toInt()))
        click("短片1")
        waitFor { error == PlaybackError.OFFLINE && !checkingCopies }
        compose.onNodeWithText("播放已离线视频").assertIsNotEnabled()
        compose.waitUntil(5000) { repository.state.value.files.isEmpty() }
    }

    @Test fun pauseClearContinueCancel() {
        render(listOf(8 * 1024 * 1024), null)
        site.slow = 0
        compose.onNodeWithText("短片0").performTouchInput { longClick() }
        click("确认下载")
        compose.waitUntil(15000) { (repository.state.value.tasks["00"]?.written ?: 0) > 0 }
        click("暂停")
        compose.waitUntil(5000) { repository.state.value.tasks["00"]?.status == DownloadStatus.PAUSED }
        val saved = repository.state.value.tasks.getValue("00").written
        screenshot("paused", true)
        click("关闭")
        cache.adjust(clear = true)
        assertEquals(saved, repository.state.value.partialBytes)
        compose.onNodeWithText("短片0").performTouchInput { longClick() }
        click("继续")
        compose.waitUntil(10000) { repository.state.value.partialBytes > saved }
        assertEquals(saved.toInt(), site.ranges.last().second.first)
        click("取消下载")
        click("返回")
        assertTrue(repository.state.value.tasks.isNotEmpty())
        click("取消下载")
        click("确认取消")
        compose.waitUntil(5000) { repository.state.value.tasks.isEmpty() && offlineRoot.walk().none { it.isFile } }
        assertTrue(repository.state.value.files.isEmpty())
    }

    @Test fun realCopyAfterClearAndOfflinePlayback() {
        render(listOf(0), null)
        seed(0)
        network = Route.NONE
        compose.onNodeWithText("短片0").performTouchInput { longClick() }
        click("取消")
        assertTrue(repository.state.value.tasks.isEmpty())
        compose.onNodeWithText("短片0").performTouchInput { longClick() }
        click("确认下载")
        compose.waitUntil(10000) { "00" in repository.state.value.files }
        click("关闭")
        assertTrue(site.paths.isEmpty())
        cache.adjust(clear = true)
        assertEquals(0L, cache.space().used)
        click("短片0")
        frame(0)
        ui { assertTrue(usingCopy); toggle() }
        assertTrue(site.paths.isEmpty())
        runBlocking {
            session.flush()
            assertEquals("00", fixture.db.viewing().last(revision.localId)!!.videoId)
        }
        compose.onNodeWithContentDescription("返回首页").performClick()
        compose.onNodeWithText("短片0").performTouchInput { longClick() }
        click("移除离线副本")
        click("返回")
        assertTrue("00" in repository.state.value.files)
        click("移除离线副本")
        click("确认移除")
        compose.waitUntil(5000) { "00" in repository.state.value.excluded }
    }

    @Test fun shuffledMixedRound() {
        settings = settings.copy(shuffle = true, playCount = PlayCount.unlimited)
        render(listOf(16000, 17000, 18000, 19000, 20000, 0), null)
        network = Route.NONE
        for (i in listOf(4, 1)) {
            seed(i)
            download(i)
        }
        cache.adjust(clear = true)
        seed(5)
        seed(2)
        seed(1)
        seed(0, 100)
        click("短片5")
        frame(5)
        val order = compose.runOnUiThread { session.round!!.ids }
        val expected = order.filter { it in setOf("05", "04", "02", "01") }
        assertEquals(4, expected.size)
        for (id in expected.drop(1)) {
            ui { move(true) }
            frame(id.toInt())
        }
        ui { assertEquals(order, round!!.ids) }
        assertTrue(site.paths.isEmpty())
    }

    @Test fun sparseDownloadsAndBufferPressure() {
        render(listOf(16000, 17000, 18000, 19000), null)
        cache.blocked = true
        val lists = library.playlists(revision, library.state.value.session)
        for (i in 0..1) {
            seed(i, 100)
            val tail = site.clips[i].copyOfRange(300, site.clips[i].size)
            assertTrue(cache.write(keys[i], site.movies[i].size, cache.epoch, 0, 300, tail, tail.size))
        }
        seed(2)
        seed(3)
        runBlocking { lists.create("车上看", listOf("01", "02", "03"), true) }
        compose.waitUntil(5000) { repository.state.value.tasks.size == 3 }
        assertTrue(site.paths.isEmpty())
        assertTrue(repository.state.value.tasks.values.all { it.status == DownloadStatus.QUEUED })
        cache.blocked = false
        compose.waitUntil(10000) { repository.state.value.files.size == 3 }
        download(0)
        assertEquals(listOf(1 to (100..299), 0 to (100..299)), site.ranges.toList())
        assertEquals(400L, site.sent.sumOf { it.second })
        assertEquals(400L, site.bodies.sumOf { it.second })
        assertEquals(70000L, repository.state.value.completeBytes)
        assertEquals(0L, repository.state.value.partialBytes)
    }

    @Test fun realMixedQueueAndExplicitFallback() {
        // 本例只核对切队与重连，不触发下一条的在线预取。
        settings = settings.copy(playCount = PlayCount.unlimited)
        render(listOf(16000, 17000, 18000, 19000, 20000, 0), null)
        val lists = library.playlists(revision, library.state.value.session)
        val key = runBlocking {
            lists.create("无可播内容", listOf("00", "03"))
            lists.create("出发", listOf("04", "01"), true)
        }
        compose.waitUntil(15000) { repository.state.value.files.size == 2 }
        assertEquals(2, site.paths.size)
        assertTrue(runBlocking { fixture.db.viewing().last(revision.localId) } == null)
        network = Route.NONE
        cache.adjust(clear = true)
        seed(5)
        seed(2)
        seed(1)
        seed(0, 100)
        click("短片5")
        frame(5)
        for (i in listOf(4, 2, 1)) {
            ui { move(true) }
            frame(i)
        }
        network = Route.OTHER
        Thread.sleep(350)
        ui { assertEquals("01", turn?.id) }
        network = Route.NONE
        compose.onNodeWithContentDescription("返回首页").performClick()
        click("播放列表")
        click("无可播内容")
        click("播放全部")
        waitFor { error == PlaybackError.OFFLINE && offlineIds.size == 2 }
        screenshot("fallback", true)
        click("播放已离线视频")
        waitFor { playing && frame && usingCopy && turn?.id in setOf("04", "01") }
        assertEquals(2, site.paths.size)
        runBlocking { assertTrue(fixture.db.playlists().find(revision.localId, key)!!.autoOffline) }
    }

    @Test fun p5RemovedWithCacheCopyAndOnlineExhaustion() {
        settings = settings.copy(loop = true)
        val files = mutableMapOf<String, LocalCopy>()
        val copies = object : LocalCopies {
            override suspend fun find(revision: HomeRevision, id: String) = files[id]
            override suspend fun ids(revision: HomeRevision) = files.keys.toList()
        }
        render(listOf(16000, 17000, 18000, 19000), copies)
        val lists = library.playlists(revision, library.state.value.session)
        seed(3)
        seed(1)
        val file = File(dir.parentFile, "p5-copy.mp4")
        file.writeBytes(site.clips[2])
        val film = runBlocking { fixture.db.film(revision, "02")!! }
        files["02"] = LocalCopy(film, file)
        runBlocking {
            lists.create("出发", listOf("03", "02", "00", "01"))
            lists.create("已失效", listOf("03"))
            fixture.apply(Sample(2, 2, cover = false, movies = site.movies), site.scope)
        }
        ui { library.activate(site.scope, false) }
        compose.waitUntil(10000) { library.state.value.revision?.sequence == 2L }
        network = Route.NONE
        click("播放列表")
        click("出发")
        click("播放全部")
        frame(2)
        runBlocking {
            session.flush()
            val point = fixture.db.viewing().point(revision.localId)!!
            assertEquals("02", point.videoId)
            assertEquals(point.videoId, fixture.db.viewing().point(revision.localId, point.origin!!.purpose)!!.videoId)
        }
        ui { move(true) }
        frame(1)
        assertTrue(site.paths.isEmpty())
        compose.onNodeWithContentDescription("返回首页").performClick()
        network = Route.OTHER
        click("播放列表")
        click("已失效")
        click("播放全部")
        waitFor { error == PlaybackError.OFFLINE }
        compose.onNodeWithText("当前列表暂无可播放的视频").assertIsDisplayed()
        Thread.sleep(500)
        ui { assertFalse(playing); assertEquals("03", turn?.id) }
        assertTrue(site.paths.isEmpty())
        compose.onNodeWithContentDescription("返回首页").performClick()
        click("管理")
        click("清理失效视频")
        click("确认清理")
        compose.waitUntilExactlyOneExists(hasText("0 条 · 待同步"), 10000)
        val rows = runBlocking { fixture.db.playlists().observe(revision.localId).first() }
        assertEquals(4, rows.single { it.name == "出发" }.count)
        assertTrue(coverage(3).complete)
        file.delete()
    }

    @Test fun offlineCandidatesAndRecovery() {
        val files = mutableMapOf<String, LocalCopy>()
        val local = object : LocalCopies {
            override suspend fun find(revision: HomeRevision, id: String) = files[id]
            override suspend fun ids(revision: HomeRevision) = files.keys.toList()
        }
        network = Route.NONE
        settings = settings.copy(loop = true)
        render(listOf(16000, 17000, 18000, 19000, 20000, 0), local)
        seed(5)
        seed(2)
        seed(0, 100)
        click("短片5")
        frame(5)
        ui { move(true) }
        frame(2)
        ui { move(false) }
        frame(5)
        ui { toggle() }
        for (i in listOf(4, 2, 1)) {
            val film = runBlocking { fixture.db.film(revision, "0$i")!! }
            val file = File(app.cacheDir, "p4-copy-$i.mp4")
            file.writeBytes(site.clips[i])
            files["0$i"] = LocalCopy(film, file)
        }
        ui { toggle() }
        for (i in listOf(4, 2, 1)) {
            ui { move(true) }
            frame(i)
        }
        ui { toggle() }
        assertTrue(site.paths.isEmpty())
        network = Route.OTHER
        Thread.sleep(450)
        ui {
            assertFalse(playing)
            assertEquals("01", turn?.id)
            move(true)
        }
        waitFor { turn?.id == "00" && frame && !playing }
        ui { toggle() }
        frame(0)
        assertTrue(site.paths.single().endsWith("-0.mp4"))
        runBlocking {
            session.flush()
            assertFalse("03" in library.orderedIds(revision, VideoQuery(watched = Watched.SEEN))!!)
        }
        ui { close() }
        files.values.forEach { it.file.delete() }
    }

    @Test fun interruptedPointRemovedCandidateAndRetry() {
        settings = settings.copy(loop = true)
        render(listOf(16000, 17000, 0))
        click("短片2")
        frame(2)
        waitFor { position >= 400 }
        ui { toggle() }
        runBlocking {
            val removed = fixture.dao.video(revision.localId, "01")!!
            fixture.dao.writeVideos(listOf(removed.copy(available = false)))
        }
        if (!coverage(1).complete) seed(1)
        network = Route.NONE
        ui {
            playerFailed(player!!, turn!!, androidx.media3.common.PlaybackException(null,
                StreamFailure(Problem.NETWORK), androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        }
        waitFor { error == PlaybackError.OFFLINE }
        val point = runBlocking {
            session.flush()
            fixture.db.viewing().point(revision.localId)!!
        }
        assertEquals("02", point.videoId)
        assertTrue(point.positionMs >= 400L)
        assertEquals(PlayIntent.INTERRUPTED, point.intent)
        network = Route.OTHER
        Thread.sleep(400)
        ui {
            assertFalse(playing)
            assertEquals("02", turn?.id)
            assertEquals(point.positionMs, position)
            retry()
        }
        waitFor { frame && !playing }
        ui { assertEquals(1L, turn?.pass) }
    }

    @Test fun loopWithoutCandidatesAndMobileNotice() {
        settings = settings.copy(loop = true)
        carLayout = true
        size = DpSize(720.dp, 1100.dp)
        network = Route.NONE
        render(listOf(0, 17000, 18000))
        click("短片2")
        waitFor { error == PlaybackError.OFFLINE }
        assertTrue(site.paths.isEmpty())
        screenshot("car-offline")
        network = Route.MOBILE
        click("重试")
        frame(2)
        waitFor { notice == "正在使用移动网络，继续播放" }
        screenshot("car-mobile")
        ui { toggle() }
        compose.onNodeWithContentDescription("更多操作").performClick()
        click("视频详情")
        compose.waitUntilExactlyOneExists(hasText("完整缓存"), 5000)
        screenshot("car-detail", true)
    }

    @Test fun lateStorageWritesAcrossBothEntrances() {
        render(listOf(0), null)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val startedLimit = CompletableDeferred<Unit>()
        val releaseLimit = CompletableDeferred<Unit>()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val quota = compose.onNodeWithText("离线视频配额")
        val limit = compose.onNodeWithText("播放缓存上限")
        fun settingsEntry() {
            compose.onNodeWithContentDescription("设置").performClick()
            compose.onNodeWithText("离线与缓存").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("播放缓存上限"), 8000)
        }
        fun offlineEntry() {
            compose.onNodeWithTag("navigation-Offline").performClick()
            click("空间管理")
            compose.waitUntilExactlyOneExists(hasText("播放缓存上限"), 8000)
        }
        fun setQuota() {
            quota.performScrollTo().performClick()
            compose.onNode(hasSetTextAction()).performTextReplacement("2")
            click("保存")
        }
        try {
            beforeStorage = {
                calls.incrementAndGet()
                entered.complete(Unit)
                release.await()
                throw java.io.IOException()
            }
            settingsEntry()
            setQuota()
            compose.waitUntil(5000) { entered.isCompleted }
            compose.onNodeWithContentDescription("返回设置").performClick()
            compose.onNodeWithContentDescription("返回首页").performClick()
            offlineEntry()
            quota.performScrollTo().assertIsNotEnabled()
            compose.onNodeWithText("正在保存…").assertExists()
            assertEquals(1, calls.get())
            release.complete(Unit)
            compose.waitUntilExactlyOneExists(hasText("离线视频配额未保存", substring = true), 5000)
            assertEquals(10 * GB, cache.offlineLimit())
            assertNull(settings.offlineQuota)
            beforeStorage = {
                calls.incrementAndGet()
                startedLimit.complete(Unit)
                releaseLimit.await()
            }
            limit.performScrollTo().performClick()
            click("关闭")
            click("确认调整")
            compose.waitUntil(5000) { startedLimit.isCompleted }
            compose.onNodeWithContentDescription("返回离线页").performClick()
            settingsEntry()
            limit.performScrollTo().assertIsNotEnabled()
            assertEquals(2, calls.get())
            assertEquals(3 * GB, cache.limit)
            releaseLimit.complete(Unit)
            compose.waitUntilExactlyOneExists(hasText("播放缓存上限") and isEnabled(), 5000)
            assertEquals(CacheLimit.OFF, settings.cacheLimit)
            assertEquals(settings.cacheLimit.bytes, cache.limit)
            compose.onNodeWithText("离线视频配额未保存", substring = true).assertExists()
            beforeStorage = {}
            setQuota()
            compose.waitUntilExactlyOneExists(hasText("配额已保存"), 5000)
            assertEquals(2 * GB, settings.offlineQuota)
            assertEquals(settings.offlineQuota, cache.offlineLimit())
        } finally {
            release.complete(Unit)
            releaseLimit.complete(Unit)
        }
    }

    @Test fun independentStorageFailuresAndRetry() {
        render(listOf(0), null)
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNodeWithText("离线与缓存").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("播放缓存上限"), 8000)
        fun quota() {
            compose.onNodeWithText("离线视频配额").performScrollTo().performClick()
            compose.onNode(hasSetTextAction()).performTextReplacement("2")
            click("保存")
        }
        fun limit() {
            compose.onNodeWithText("播放缓存上限").performScrollTo().performClick()
            click("关闭")
            click("确认调整")
        }
        rejectStorage = true
        quota()
        val failed = hasText("离线视频配额未保存", substring = true)
        compose.waitUntilExactlyOneExists(failed, 5000)
        assertEquals(10 * GB, cache.offlineLimit())
        limit()
        compose.waitUntilExactlyOneExists(hasText("播放缓存上限未保存", substring = true), 5000)
        assertEquals(3 * GB, cache.limit)
        rejectStorage = false
        limit()
        compose.waitUntil(5000) { cache.limit == 0L }
        compose.onNode(failed).assertExists()
        compose.waitUntilExactlyOneExists(hasText("离线视频配额") and isEnabled(), 5000)
        quota()
        compose.waitUntilDoesNotExist(failed, 5000)
        assertEquals(2 * GB, cache.offlineLimit())
    }

    @Test fun storageBothLayouts() {
        render(listOf(0))
        seed(0)
        val cover = landscape(1).reference()
        runBlocking { assertNotNull(covers.load(revision, cover)) }
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNodeWithText("离线与缓存").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("播放缓存上限"), 8000)
        screenshot("phone-dark")
        ui { dark = false }
        screenshot("phone-light")
        compose.runOnUiThread {
            carLayout = true
            size = DpSize(720.dp, 1100.dp)
        }
        compose.waitUntilExactlyOneExists(hasText("系统预留 ${reserve(cache.carDevice) / GB} GB", substring = true), 5000)
        screenshot("car-light")
        ui { dark = true }
        screenshot("car-dark")
        ui { size = DpSize(1024.dp, 600.dp) }
        screenshot("car-landscape")
        ui { size = DpSize(320.dp, 640.dp) }
        screenshot("narrow")
        compose.onNodeWithText("清理封面缓存").performScrollTo().performClick()
        screenshot("narrow-confirm", true)
        click("取消")
        assertTrue(images.size > 0)
        compose.onNodeWithText("清理封面缓存").performScrollTo().performClick()
        click("确认清理")
        compose.waitUntil(5000) { images.size == 0L }
        assertTrue(coverage(0).complete)
        runBlocking {
            val offline = CoverLoader(this, { images }) { _, _ -> error("断网") }
            assertNull(offline.load(revision, cover))
            assertNotNull(covers.load(revision, cover))
        }
        compose.runOnUiThread {
            size = DpSize(360.dp, 800.dp)
            carLayout = false
        }
        compose.waitUntilExactlyOneExists(hasText("系统预留 ${reserve(cache.carDevice) / GB} GB", substring = true), 5000)
        compose.onNodeWithText("播放缓存上限").performScrollTo().performClick()
        screenshot("limits", true)
        click("256 MB")
        click("取消")
        assertEquals(3 * GB, cache.limit)
        click("播放缓存上限")
        click("关闭")
        click("确认调整")
        compose.waitUntil(5000) { cache.limit == 0L && cache.space().used == 0L }
        assertTrue(images.size > 0)
        compose.waitForIdle()
        compose.onNodeWithText("清理播放缓存").assertIsNotEnabled()
        compose.onNodeWithContentDescription("返回设置").performClick()
        compose.waitUntilExactlyOneExists(hasText("离线与缓存"), 5000)
        compose.onNodeWithText("离线与缓存").performScrollTo().assertIsDisplayed()
    }

    @Test fun prefetch8() = prefetch(8)
    @Test fun prefetch24() = prefetch(24)
    private fun prefetch(mb: Int) {
        val length = mb * MB
        render(listOf(17000, length.toInt(), -1))
        click("短片2")
        frame(2)
        frame(2, 2)
        frame(2, 3)
        assertTrue(coverage(2).complete)
        val a = site.movies[2].size
        assertEquals(listOf(a, 0L, 0L), (1..3).map { count(2, it) })
        assertEquals(a, site.sent.filter { it.first == 2 }.sumOf { it.second })
        assertEquals(a, site.bodies.filter { it.first == 2 }.sumOf { it.second })
        assertTrue("B 覆盖=${coverage(1)} 正文=${site.bodies} 统计=$totals", coverage(1).complete)
        assertEquals(length, count(1, 0))
        assertEquals(0L, count(0, 0))
        assertEquals(2, site.paths.size)
        assertEquals(length, site.bodies.filter { it.first == 1 }.sumOf { it.second })
        assertEquals(length, site.sent.filter { it.first == 1 }.sumOf { it.second })
        runBlocking {
            session.flush()
            assertEquals(setOf("02"), library.orderedIds(revision, VideoQuery(watched = Watched.SEEN))!!.toSet())
            assertEquals(setOf("02"), library.viewing.history(revision.localId).first().map { it.videoId }.toSet())
            assertEquals("02", fixture.db.viewing().point(revision.localId)?.videoId)
        }
        report("${mb}MB 预取 $totals 站点=${site.sent} 正文=${site.bodies} 区间=${coverage(1).ranges}")
        network = Route.NONE
        frame(1)
        ui { toggle() }
        assertEquals(0, count(1, 1))
        assertTrue(count(1, 1, ByteSource.CACHE) > 0)
        report("切入 $totals")
    }

    @Test fun disabledDoesNotWriteOrPreload() {
        cache.adjust(0)
        render(listOf(17000, 0))
        click("短片1")
        frame(1, 2)
        assertEquals(0L, count(0, 0))
        assertEquals(0L, cache.space().used)
        assertTrue(site.paths.all { it.endsWith("-1.mp4") })
    }

    @Test fun stopSlowNextOnBackgroundSeekClearOrScopeChange() {
        render(listOf(17000, (8 * MB).toInt(), 0))
        site.slow = 1
        click("短片2")
        frame(2)
        compose.waitUntil(6000) { coverage(1).bytes > 0 }
        ui { leave() }
        val afterBackground = count(1, 0)
        Thread.sleep(400)
        assertEquals(afterBackground, count(1, 0))
        ui { enter() }
        frame(2)
        compose.waitUntil(6000) { count(1, 0) > afterBackground }
        ui { assertTrue(seek(input, 500)) }
        val afterSeek = count(1, 0)
        compose.waitUntil(6000) { count(1, 0) > afterSeek }
        val cleared = cache.adjust(clear = true)
        assertEquals(site.movies[2].size, cleared.pending)
        assertTrue(cleared.released > 0)
        Thread.sleep(500)
        assertEquals(0L, coverage(1).bytes)
        ui { move(true); move(true) }
        frame(0)
        compose.waitUntil(5000) { cache.space().pending == 0L }
        ui { jump("02") }
        frame(2)
        compose.waitUntil(6000) { coverage(1).bytes > 0 }
        ui { library.activate(null, false) }
        waitFor { error == PlaybackError.CHANGED }
        val canceled = count(1, 0)
        Thread.sleep(450)
        assertEquals(canceled, count(1, 0))
    }

    @Test fun throttledHandoffAndCancellation() {
        render(listOf(17000, (8 * MB).toInt(), 0))
        site.slow = 1
        click("短片2")
        frame(2)
        compose.waitUntil(6000) { coverage(1).bytes > 0 }
        val prefix = coverage(1).bytes
        assertFalse(coverage(1).complete)
        val start = SystemClock.elapsedRealtime()
        site.slow = -1
        ui { move(true) }
        frame(1)
        val elapsed = SystemClock.elapsedRealtime() - start
        val requests = site.ranges.filter { it.first == 1 }.map { it.second }
        report("限速交接 prefix=$prefix 耗时=$elapsed ms $totals 请求=$requests 正文=${site.bodies}")
        assertTrue(elapsed < 6000)
        // 提取器只读开头、尾部 moov 和样本，跳过 free 盒。无需读完已提交前缀。
        assertTrue(count(1, 1, ByteSource.CACHE) > 0)
        assertEquals(0, requests.first().first)
        assertTrue(requests.size > 1)
        assertTrue(requests.drop(1).all { it.first >= prefix })
    }
}
