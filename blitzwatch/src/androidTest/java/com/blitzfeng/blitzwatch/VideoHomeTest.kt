@file:OptIn(coil.annotation.ExperimentalCoilApi::class)

package com.blitzfeng.blitzwatch

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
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

    private fun sample(count: Int, sequence: Int) =
        Sample(count, sequence, title = "山海来信 · ", pictures = pictures.keys.toList())

    @After fun close() = f.close()

    private fun render(n: Int) {
        runBlocking { f.apply(sample(n, 1)) }
        compose.runOnUiThread {
            val owner = compose.activity.lifecycleScope
            val repository = MediaLibraryRepository(owner, { f.db }, {
                failure?.let { fail(it) }
                LibraryRequest(demo, update.decode(), { error("合成库") }) { it() }
            }) { false }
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
                        Surface(Modifier.fillMaxSize().testTag("viewport"), color = MaterialTheme.colorScheme.background) {
                            WatchNavigation(
                                WatchState(WatchSettings()), DisplayMode(size.width != 360.dp, dark),
                                {}, {}, false, {}, {}, {}, connection = editor,
                                library = repository, covers = covers, onCheckOnStart = {},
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
                compose.onNodeWithContentDescription("排序").assertIsNotEnabled()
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
        grid.performScrollToIndex(62)
        video(57)
        fun top() = compose.onNodeWithText("山海来信 · 57").getUnclippedBoundsInRoot().top
        val initial = top()
        grid.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { it(0f, 80f) }
        compose.waitForIdle()
        val offset = top()
        check(offset < initial)
        tester.emulateSavedInstanceStateRestore()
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
