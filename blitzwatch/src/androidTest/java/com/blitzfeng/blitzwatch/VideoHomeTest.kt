@file:OptIn(coil.annotation.ExperimentalCoilApi::class)

package com.blitzfeng.blitzwatch

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.test.platform.app.InstrumentationRegistry
import coil.disk.DiskCache
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.ui.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
internal class VideoHomeTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val f = LibraryFixture()
    private val pictures = (0..11).map { landscape(it) }.associateBy { it.reference() }
    private val grid get() = compose.onNodeWithTag("home-grid")
    private var size by mutableStateOf(DpSize(360.dp, 800.dp))
    private var dark by mutableStateOf(false)
    @Volatile private var failure: Problem? = null
    @Volatile private var update = sample(145, 2)

    private lateinit var repo: MediaLibraryRepository
    private var order by mutableStateOf(VideoOrder.DOWNLOADED)
    private fun sample(count: Int, sequence: Int, filters: Boolean = false) =
        Sample(count, sequence, title = "山海来信 · ", filterDemo = filters, pictures = pictures.keys.toList())

    @After fun close() = f.close()

    private fun render(n: Int, filters: Boolean = false, realOrder: Boolean = false) {
        runBlocking { f.apply(sample(n, 1, filters)) }
        compose.runOnUiThread {
            val owner = compose.activity.lifecycleScope
            val repository = MediaLibraryRepository(owner, { f.db }, {
                failure?.let { fail(it) }
                LibraryRequest(demo, update.decode(), { error("合成库") }) { it() }
            }) { false }
            val model = androidx.lifecycle.ViewModelProvider(compose.activity)[WatchViewModel::class.java]
            repo = repository
            val editor = ConnectionEditor(owner, object : Connections {
                override suspend fun restore() = demo
                override suspend fun login(site: String, username: String, password: String) = error("合成库")
                override suspend fun recheck(saved: LibraryScope) = error("合成库")
            }, repository::activate)
            val storage = DiskCache.Builder()
                .directory(File(compose.activity.cacheDir, "grid-${UUID.randomUUID()}"))
                .maxSizeBytes(256L * 1024 * 1024).build()
            val covers = CoverLoader(owner, { storage }) { _, cover -> pictures.getValue(cover) }
            compose.activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size) then
                    DeviceConfigurationOverride.FontScale(if (size.width == 320.dp) 1.6f else 1f)) {
                    WatchTheme(dark) {
                        val frame = if (filters && size.width == 360.dp) Modifier.systemBarsPadding() else Modifier
                        Surface(frame.fillMaxSize().testTag("viewport"), color = MaterialTheme.colorScheme.background) {
                            val saved by model.state.collectAsState()
                            if (realOrder && saved.settings == null) return@Surface
                            WatchNavigation(
                                if (realOrder) saved else WatchState(WatchSettings(order = order)), DisplayMode(size.width != 360.dp, dark),
                                {}, {}, false, {}, {}, {}, connection = editor,
                                library = repository, covers = covers, onOrder = { if (realOrder) model.selectOrder(it) else order = it }, onCheckOnStart = {},
                            )
                        }
                    }
                }
            }
        }
        waitGrid()
    }

    private fun waitGrid() = compose.waitUntilExactlyOneExists(hasTestTag("home-grid"), 15000)
    private fun video(id: Int) {
        val name = "山海来信 · $id"
        compose.waitUntilExactlyOneExists(hasText(name), 15000)
        compose.onNodeWithText(name).assertIsDisplayed()
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("p21Screens") != "true") return
        val bitmap = compose.onNodeWithTag("viewport").captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "p21-$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private val panel get() = hasAnyAncestor(hasTestTag("filter-panel"))
    private val input get() = compose.onNodeWithTag("filter-input")

    private fun click(label: String) = compose.onNode(hasText(label) and hasClickAction()).performClick()
    private fun option(label: String) = compose.onNode(panel and hasText(label) and hasClickAction())
    private fun waitOption(label: String) = compose.waitUntilExactlyOneExists(panel and hasText(label), 15000)
    private fun count(n: Int) = compose.waitUntilExactlyOneExists(hasTestTag("result-count") and hasText("$n"), 15000)
    private fun back() = androidx.test.espresso.Espresso.pressBack()

    private fun screenshot(name: String, sheet: Boolean = false) {
        if (InstrumentationRegistry.getArguments().getString("p22Screens") != "true") return
        compose.waitForIdle()
        val bitmap = if (sheet) InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            else compose.onNodeWithTag("viewport").captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "p22-$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun carFiltersAndWindows() {
        size = DpSize(720.dp, 1100.dp)
        dark = true
        render(12, filters = true)
        click("作者")
        waitOption("远山")
        input.performTextReplacement("夏")
        option("远山").assertDoesNotExist()
        count(12)
        input.performTextClearance()
        option("远山").performClick()
        count(3)
        video(11)
        video(7)
        val first = compose.onNodeWithText("山海来信 · 11").getUnclippedBoundsInRoot()
        check(first.top == compose.onNodeWithText("山海来信 · 7").getUnclippedBoundsInRoot().top)
        compose.waitUntil(10000) {
            compose.onAllNodesWithTag("cover", useUnmergedTree = true).fetchSemanticsNodes().size == 3
        }
        screenshot("car-dark")
        compose.runOnIdle { dark = false }
        option("远山").assertIsSelected()
        screenshot("car-light")
        click("标签")
        waitOption("自然")
        input.performTextReplacement("旅")
        option("自然").assertDoesNotExist()
        count(3)
        input.performTextClearance()
        option("自然").performClick()
        option("旅行").performClick()
        count(1)
        video(7)
        option("满足任一").performScrollTo().performClick()
        count(3)
        compose.runOnIdle { size = DpSize(1024.dp, 600.dp) }
        waitGrid()
        screenshot("landscape")
        click("搜索")
        input.performTextReplacement("山海来信 · 1")
        input.performTextReplacement("不匹配")
        input.performTextReplacement(" · 7")
        input.performImeAction()
        count(1)
        video(7)
        screenshot("car-search")
        back()
        compose.onNodeWithTag("filter-panel").assertDoesNotExist()
        count(1)
        compose.onNodeWithContentDescription("移除· 7").performClick()
        count(3)
        click("标签")
        click("清空标签")
        count(3)
        click("标签")
        compose.onNodeWithTag("filter-panel").assertDoesNotExist()
        compose.runOnIdle { size = DpSize(320.dp, 640.dp); dark = true }
        waitGrid()
        compose.onNodeWithText("标签").performScrollTo().performClick()
        waitOption("自然")
        compose.onNodeWithContentDescription("收起").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        screenshot("narrow")
        compose.onNodeWithTag("filter-options").performScrollToNode(hasText("已看"))
        option("已看").performClick()
        count(0)
        compose.onNodeWithContentDescription("收起").performClick()
        click("清空条件")
        count(12)
    }

    @Test fun phoneDraftSearchCancelAndNoMatches() {
        render(12, filters = true)
        click("标签")
        waitOption("自然")
        option("自然").performClick()
        waitOption("查看 6 条")
        count(12)
        screenshot("phone-light", true)
        compose.runOnIdle { dark = true }
        waitOption("查看 6 条")
        screenshot("phone-dark", true)
        compose.onNodeWithContentDescription("关闭").performClick()
        count(12)
        click("作者")
        waitOption("远山")
        option("远山").performClick()
        count(3)
        click("标签")
        waitOption("自然")
        option("自然").assertIsNotSelected().performClick()
        option("旅行").performClick()
        waitOption("查看 1 条")
        option("满足任一").performScrollTo().performClick()
        waitOption("查看 3 条")
        option("查看 3 条").performClick()
        compose.onNodeWithContentDescription("移除旅行").assertExists()
        compose.onNodeWithContentDescription("搜索").performClick()
        input.performClick()
        input.performTextReplacement("山海来信")
        input.performTextReplacement("无匹配")
        input.performTextReplacement("11")
        waitOption("查看 1 条")
        option("查看 1 条").assertIsDisplayed()
        screenshot("phone-ime", true)
        input.performImeAction()
        screenshot("phone-search", true)
        back()
        compose.waitUntilDoesNotExist(hasTestTag("filter-panel"), 5000)
        count(3)
        compose.onNodeWithContentDescription("排序").performClick()
        click("点赞最多")
        compose.onNodeWithContentDescription("搜索").performClick()
        input.performTextReplacement("不存在")
        waitOption("查看 0 条")
        click("查看 0 条")
        count(0)
        compose.onNodeWithText("没有匹配的短视频").assertIsDisplayed()
        screenshot("phone-empty")
        click("清空条件")
        count(12)
        compose.onNodeWithText("点赞最多").assertIsDisplayed()
        compose.onNodeWithContentDescription("搜索").performClick()
        waitOption("远山")
        option("远山").performClick()
        waitOption("查看 3 条")
        option("清空搜索").performClick()
        waitOption("查看 12 条")
        option("按作者查找").assertIsDisplayed().performClick()
        compose.onNodeWithText("全部作者").assertExists()
        waitOption("远山")
        option("自然").assertDoesNotExist()
        option("夏川").performClick()
        count(3)
        click("全部")
        count(12)
    }

    @Test fun filteredNonZeroAnchorAndStaleDraftOnRefresh() {
        render(120, filters = true)
        click("作者")
        waitOption("远山")
        option("远山").performClick()
        count(30)
        waitGrid()
        grid.performScrollToIndex(14)
        video(63)
        grid.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { it(0f, 70f) }
        compose.waitForIdle()
        fun top() = compose.onNodeWithText("山海来信 · 63").getUnclippedBoundsInRoot().top
        val before = top()
        check(before < grid.getUnclippedBoundsInRoot().top)
        click("标签")
        waitOption("旅行")
        option("旅行").performClick()
        waitOption("查看 10 条")
        back()
        compose.waitUntilDoesNotExist(hasTestTag("filter-panel"), 5000)
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNodeWithContentDescription("返回首页").performClick()
        waitGrid()
        count(30)
        video(63)
        check(top() == before)
        update = sample(144, 2, true)
        click("检查更新")
        count(36)
        video(63)
        check(top() == before)
        click("标签")
        compose.onNodeWithTag("filter-panel").assertExists()
        waitOption("旅行")
        option("旅行").performClick()
        waitOption("查看 12 条")
        update = sample(2, 3, true)
        compose.runOnIdle { repo.refresh() }
        waitOption("查看 0 条")
        option("查看 0 条").performClick()
        count(0)
        compose.onNodeWithContentDescription("移除作者 · 0").performClick()
        count(1)
        compose.onNodeWithContentDescription("移除旅行").performClick()
        count(2)
    }

    @Test fun changingLayoutOrScopeCannotSubmitOldDraft() {
        val other = demo.copy(accountId = 8)
        runBlocking { f.apply(sample(24, 1, true), other) }
        render(12, filters = true)
        click("标签")
        waitOption("自然")
        option("自然").performClick()
        waitOption("查看 6 条")
        compose.runOnIdle { size = DpSize(720.dp, 1100.dp) }
        count(12)
        option("自然").assertIsNotSelected().performClick()
        count(6)
        compose.runOnIdle {
            repo.activate(other, false)
            repo.activate(demo, false)
        }
        count(12)
        compose.onNodeWithTag("filter-panel").assertDoesNotExist()
        compose.onNodeWithTag("conditions").assertDoesNotExist()
    }

    @Test fun coldStartOrder() {
        val phase = InstrumentationRegistry.getArguments().getString("p22Restart")
        render(120, filters = true, realOrder = true)
        fun sort(label: String) {
            compose.onNodeWithContentDescription("排序").performClick()
            compose.onNode(hasText(label) and hasAnyAncestor(isPopup())).performClick()
            compose.waitUntilExactlyOneExists(hasText(label) and hasContentDescription("排序"), 10000)
            waitGrid()
        }
        if (phase != "read") {
            grid.performScrollToIndex(54)
            video(65)
            sort("最近发布")
            video(119)
            sort("点赞最多")
        }
        compose.onNodeWithText("点赞最多").assertIsDisplayed()
        video(99)
        if (phase != "write") sort("最近下载")
    }

    @Test fun dayNightSizesAndLastRow() {
        render(120)
        for ((w,h) in listOf(360 to 800, 720 to 1100, 1024 to 600, 320 to 640)) {
            for (night in listOf(false, true)) {
                compose.runOnIdle { size = DpSize(w.dp, h.dp); dark = night }
                waitGrid()
                grid.performScrollToIndex(0)
                video(119)
                val columns = when (w) { 360 -> 2; 320 -> 1; else -> 3 }
                val first = compose.onNodeWithText("山海来信 · 119").getUnclippedBoundsInRoot()
                val next = compose.onNodeWithText("山海来信 · ${119 - columns + 1}").getUnclippedBoundsInRoot()
                check(first.top == next.top)
                compose.onNode(hasText("设置") or hasContentDescription("设置")).assertIsDisplayed()
                    .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                compose.onNodeWithContentDescription("上次成功检查", substring = true).assertIsDisplayed()
                compose.onNodeWithContentDescription("排序").assertIsEnabled()
                compose.waitUntil(10000) {
                    compose.onAllNodesWithTag("cover", useUnmergedTree = true).fetchSemanticsNodes().size >= columns
                }
                val label = "$w-" + if (night) "dark" else "light"
                capture(label)
                grid.performScrollToIndex(119)
                video(0)
                compose.onNodeWithText("发布日期未知").assertIsDisplayed()
                if (w == 360 && night) capture("last")
            }
        }
    }

    @Test fun narrowCarLargeCountAndLibraryStates() {
        var state by mutableStateOf(LibraryState())
        compose.runOnUiThread {
            compose.activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then
                    DeviceConfigurationOverride.FontScale(1.6f)) {
                    WatchTheme(true) {
                        Surface(Modifier.fillMaxSize().testTag("viewport"), color = MaterialTheme.colorScheme.background) {
                            HomeScreen(true, ConnectionState(Step.IDLE, state.scope), library = state) {}
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("网盘配置").performScrollTo().assertIsEnabled()
        compose.runOnIdle { state = LibraryState(demo, checking = true) }
        compose.onNodeWithText("正在建立视频库", substring = true).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { state = LibraryState(demo, problem = Problem.NETWORK) }
        compose.onNodeWithText("重试").performScrollTo().assertIsEnabled()
        compose.runOnIdle { state = LibraryState(demo, count = 0) }
        compose.onNodeWithText("视频库为空", substring = true).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            state = LibraryState(demo, count = 10000,
                revision = HomeRevision(demo, "local", 1, "version", "digest", 10000))
        }
        compose.onNodeWithText("10000").assertIsDisplayed()
        compose.onNodeWithText("短视频").assertIsDisplayed()
        compose.onNodeWithText("设置").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("检查").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithContentDescription("排序").assertIsDisplayed()
    }

    @Test fun pullRefreshFailureAndAnchorAcrossColumnsAndSettings() {
        render(120)
        failure = Problem.NETWORK
        grid.performTouchInput { swipeDown(durationMillis = 500) }
        compose.waitUntilExactlyOneExists(hasText("重试"), 10000)
        grid.performScrollToIndex(54)
        video(65)
        failure = null
        compose.onNodeWithText("重试").performClick()
        compose.waitUntilExactlyOneExists(hasText("已更新，新增 25 条视频"), 15000)
        waitGrid()
        video(65)
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNodeWithContentDescription("返回首页").performClick()
        waitGrid()
        video(65)
        compose.runOnIdle { dark = true; size = DpSize(1024.dp, 600.dp) }
        waitGrid()
        video(65)
        failure = Problem.NETWORK
        compose.onNodeWithText("检查更新").performClick()
        compose.waitUntilExactlyOneExists(hasText("重试"), 10000)
        video(65)
        capture("failed")
        failure = null
        update = sample(39, 3)
        compose.onNodeWithText("重试").performClick()
        compose.waitUntilExactlyOneExists(hasText("39"), 10000)
        waitGrid()
        video(0)
        update = sample(0, 4)
        compose.onNodeWithText("检查更新").performClick()
        compose.waitUntilExactlyOneExists(hasText("视频库为空", substring = true), 10000)
        compose.onNodeWithTag("home-grid").assertDoesNotExist()
    }

    @Test fun deepOffsetDoesNotHideAnchorOnNarrowerCards() {
        size = DpSize(320.dp, 640.dp)
        render(120)
        grid.performScrollToIndex(48)
        video(71)
        grid.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) {
            it(0f, 550f)
        }
        compose.waitForIdle()
        video(71)
        compose.runOnIdle { size = DpSize(360.dp, 800.dp) }
        waitGrid()
        video(71)
        check(compose.onNodeWithText("山海来信 · 71").getUnclippedBoundsInRoot().top ==
            grid.getUnclippedBoundsInRoot().top)
    }

    @Test fun savedGridRestoresNonZeroOffset() {
        runBlocking { f.apply(sample(120, 1)) }
        val owner = compose.activity.lifecycleScope
        val repository = MediaLibraryRepository(owner, { f.db }, { error("断网") }) { false }
        val app = compose.activity.application
        val covers = CoverLoader(owner, { CoverStorage.get(app) }) { _, cover ->
            pictures.getValue(cover)
        }
        compose.runOnUiThread {
            compose.activity.findViewById<android.view.ViewGroup>(android.R.id.content).removeAllViews()
            repository.activate(demo, false)
        }
        val tester = StateRestorationTester(compose)
        tester.setContent {
            val library by repository.state.collectAsState()
            WatchTheme(false) {
                HomeScreen(false, ConnectionState(Step.IDLE, demo), library = library,
                    repository = repository, covers = covers) {}
            }
        }
        waitGrid()
        compose.onNodeWithContentDescription("搜索").performClick()
        input.performTextReplacement("山海")
        waitOption("查看 120 条")
        option("查看 120 条").performClick()
        count(120)
        waitGrid()
        grid.performScrollToIndex(62)
        video(57)
        fun top() = compose.onNodeWithText("山海来信 · 57").getUnclippedBoundsInRoot().top
        val initial = top()
        grid.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { it(0f, 80f) }
        compose.waitForIdle()
        val offset = top()
        check(offset < initial)
        click("标签")
        waitOption("我的点赞")
        option("我的点赞").performScrollTo().performClick()
        waitOption("查看 0 条")
        tester.emulateSavedInstanceStateRestore()
        waitOption("查看 0 条")
        compose.onNodeWithContentDescription("关闭").performClick()
        compose.onNodeWithContentDescription("移除山海").assertExists()
        waitGrid()
        video(57)
        check(top() == offset)
    }

    @Test fun missingAndLongFieldsRetainTheirOwnLines() {
        val owner = compose.activity.lifecycleScope
        val loader = CoverLoader(owner, { error("无图") }) { _, _ -> error("无图") }
        val author = "山谷里的旅行者".repeat(16)
        val description = "沿途记录".repeat(30)
        val revision = HomeRevision(demo, "test", 1, "v1", "test", 1)
        var item by mutableStateOf(HomeVideo("01", author, description, null, null))
        compose.runOnUiThread {
            compose.activity.setContent {
                WatchTheme(false) {
                    androidx.compose.foundation.layout.Box(Modifier.size(156.dp, 234.dp)) {
                        VideoCard(false, cardRatio(false, false), item, revision, loader)
                    }
                }
            }
        }
        fun bounds(text: String) = compose.onNodeWithText(text, useUnmergedTree = true)
            .assertIsDisplayed().getUnclippedBoundsInRoot()
        check(bounds(author).bottom <= bounds(description).top)
        check(bounds(description).bottom <= bounds("发布日期未知").top)
        compose.runOnIdle { item = item.copy(author = "", description = "", publishedAtSec = 0) }
        compose.onNode(hasText("未知作者") and hasText("暂无描述") and hasText("发布日期未知"))
            .assertIsDisplayed().assertHasNoClickAction()
    }
}
