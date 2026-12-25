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
import com.blitzfeng.blitzwatch.data.library.MediaLibraryRepository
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

    private fun render() {
        runBlocking { fixture.apply(Sample(3, cover = false)) }
        compose.runOnUiThread {
            val owner = compose.activity.lifecycleScope
            repository = MediaLibraryRepository(owner, { fixture.db }, {
                failure?.let { fail(it) }
                LibraryRequest(demo, Sample(28, 2, cover = false).decode(), { error("无外部连接") }) { it() }
            }) { false }
            val editor = ConnectionEditor(owner, connections, repository::activate)
            compose.activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size) then
                    DeviceConfigurationOverride.FontScale(if (size.width == 320.dp) 1.6f else 1f)) {
                    WatchTheme(dark) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            WatchNavigation(
                                WatchState(prefs), DisplayMode(size.width != 360.dp, dark), {}, {}, false, {}, {}, {},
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
        if (InstrumentationRegistry.getArguments().getString("p12Screens") != "true") return
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "p12-$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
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
                action("检查更新")
                capture("settings-$label")
                action("启动时检查视频库").assertIsOn().performClick()
                action("启动时检查视频库").assertIsOff().performClick()
                compose.onNodeWithContentDescription("返回首页").assertIsDisplayed().performClick()
                compose.onNodeWithText("全部").assertIsSelected()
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
        compose.onNodeWithText("权限未检测", substring = true).assertExists()
        compose.onNodeWithText("已更新，新增", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("返回首页").performClick()
        action("检查更新").performClick()
        compose.waitUntil(10000) { !repository.state.value.busy }
        compose.onNodeWithText("已更新，新增", substring = true).assertDoesNotExist()
        assertEquals(0, repository.state.value.added)
    }
}
