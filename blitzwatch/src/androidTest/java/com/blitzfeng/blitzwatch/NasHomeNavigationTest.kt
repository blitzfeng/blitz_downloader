package com.blitzfeng.blitzwatch

import androidx.activity.compose.setContent
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.SettingsRepository
import com.blitzfeng.blitzwatch.data.watchStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import com.blitzfeng.blitzwatch.data.LayoutMode
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.ui.WatchNavigation
import com.blitzfeng.blitzwatch.ui.WatchState
import com.blitzfeng.blitzwatch.ui.WatchTheme
import com.blitzfeng.blitzwatch.ui.WatchViewModel
import com.blitzfeng.blitzwatch.ui.resolve
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

/** 在独立测试设备以空配置运行，验证首次使用无需先登录原网盘。 */
@OptIn(ExperimentalTestApi::class)
class NasHomeNavigationTest {
    @Target(AnnotationTarget.FUNCTION)
    private annotation class StartWithNas

    // Activity 首次组合就会按记忆的来源加载。用例开始前设置明确的初始条件，结束后恢复。
    @get:Rule(order = 0) val source: TestWatcher = object : TestWatcher() {
        private val settings by lazy {
            SettingsRepository(InstrumentationRegistry.getInstrumentation().targetContext.watchStore)
        }
        private var previous = false
        override fun starting(description: Description) = runBlocking {
            previous = settings.settings.first().homeShorts
            settings.setHomeShorts(description.getAnnotation(StartWithNas::class.java) != null)
        }
        override fun finished(description: Description) = runBlocking { settings.setHomeShorts(previous) }
    }
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private fun show(layout: LayoutMode, size: DpSize, dark: Boolean, scale: Float = 1f) {
        val preferences = WatchSettings(layout = layout)
        val model = compose.runOnIdle { ViewModelProvider(compose.activity)[WatchViewModel::class.java] }
        compose.runOnUiThread {
            compose.activity.setContent {
                DeviceConfigurationOverride(
                    DeviceConfigurationOverride.ForcedSize(size) then DeviceConfigurationOverride.FontScale(scale),
                ) {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val display = preferences.resolve(maxWidth.value.toInt(), maxHeight.value.toInt(), dark)
                        WatchTheme(display.dark) {
                            WatchNavigation(
                                state = WatchState(preferences.copy(homeShorts = model.state.collectAsStateWithLifecycle().value.settings?.homeShorts == true)),
                                display = display,
                                onLayout = {},
                                onAppearance = {},
                                portrait = false,
                                onPortrait = {},
                                onSteering = {},
                                retryRead = {},
                            )
                        }
                    }
                }
            }
        }
        selected("短视频")
    }

    private fun selected(label: String) {
        compose.waitUntilExactlyOneExists(hasText(label) and isSelected(), 10_000)
        compose.onNode(hasText(label) and isSelected()).assertIsDisplayed()
    }

    private fun select(label: String) {
        compose.onNodeWithText(label).assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        selected(label)
    }

    private fun back() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

    @StartWithNas
    @Test fun coldStartUsesSavedHomeSourceWithoutFallingBackToVps() {
        compose.waitUntilExactlyOneExists(hasText("配置家庭 NAS"), 10000)
        compose.onNodeWithContentDescription("切换短视频来源").performClick()
        compose.waitUntilExactlyOneExists(hasText("家庭 NAS") and isSelected(), 5000)
        compose.onNodeWithText("家庭 NAS").assertIsSelected()
    }

    @Test fun shortVideoBrowsingDoesNotInitializeHomeTransport() {
        show(LayoutMode.PHONE, DpSize(360.dp, 800.dp), dark = false)
        val nas = compose.runOnIdle { ViewModelProvider(compose.activity)[WatchViewModel::class.java].nas }
        compose.onNodeWithText("作者").performClick()
        compose.onNodeWithText("全部").performClick()
        compose.mainClock.advanceTimeBy(60_000)
        compose.runOnIdle { assertFalse(nas.connectionInitialized) }
        select("合集")
        compose.waitUntil(5_000) { nas.connectionInitialized }
    }

    @Test fun phoneSourceSwitchKeepsTabsAndLoginSeparate() =
        switchShorts(LayoutMode.PHONE, DpSize(320.dp, 640.dp), 1.5f)

    @Test fun carSourceSwitchKeepsTabsAndLoginSeparate() =
        switchShorts(LayoutMode.CAR, DpSize(960.dp, 540.dp), 1f)

    private fun switchShorts(layout: LayoutMode, size: DpSize, scale: Float) {
        show(layout, size, dark = layout == LayoutMode.CAR, scale = scale)
        fun choose(name: String) {
            compose.onNodeWithContentDescription("切换短视频来源").assertIsDisplayed().performClick()
            compose.waitUntilExactlyOneExists(hasText(name), 5000)
            compose.onNodeWithText(name).performScrollTo().performClick()
        }
        choose("家庭 NAS")
        compose.waitUntilExactlyOneExists(hasText("配置家庭 NAS"), 5000)
        compose.onNodeWithText("已离线").assertDoesNotExist()
        compose.onNodeWithText("播放列表").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("配置家庭 NAS").performScrollTo().performClick()
        compose.onNodeWithText("只读账号").performScrollTo().assertIsDisplayed()
        back()
        selected("短视频")
        select("合集")
        compose.onNodeWithContentDescription("切换短视频来源").assertDoesNotExist()
        select("短视频")
        compose.waitUntilExactlyOneExists(hasText("配置家庭 NAS"), 5000)
        choose("VPS")
        compose.waitUntilExactlyOneExists(hasText("已离线"), 5000)
        compose.onNodeWithText("播放列表").assertIsDisplayed()
        compose.onNodeWithText("配置家庭 NAS").assertDoesNotExist()
    }

    @StartWithNas
    @Test fun phoneHomePlaylistWithoutOffline() = homePlaylist(LayoutMode.PHONE, DpSize(360.dp, 800.dp))

    @StartWithNas
    @Test fun carHomePlaylistWithoutOffline() = homePlaylist(LayoutMode.CAR, DpSize(960.dp, 540.dp))

    private fun homePlaylist(layout: LayoutMode, size: DpSize) {
        val car = layout == LayoutMode.CAR
        show(layout, size, dark = car)
        compose.waitUntilExactlyOneExists(hasText("配置家庭 NAS"), 10000)
        compose.runOnIdle {
            val repo = ViewModelProvider(compose.activity)[WatchViewModel::class.java].nas.shorts.library
            repo.loadShort = { _, _ -> Sample(3, cover = false).decode() }
            repo.activate(demo.copy(site = "https://${java.util.UUID.randomUUID()}.invalid/", libraryId = "short:demo"), true)
        }
        compose.waitUntilExactlyOneExists(hasText("播放列表") and isEnabled(), 10000)
        compose.onNodeWithText("已离线").assertDoesNotExist()
        compose.onNodeWithText("播放列表").assertIsDisplayed().performClick()
        val create = if (car) "新建列表" else "新建播放列表"
        compose.waitUntilExactlyOneExists(hasText(create), 5000)
        compose.onNodeWithText(create).performClick()
        compose.waitUntilExactlyOneExists(hasText("列表名称"), 5000)
        compose.onNodeWithText("本机自动离线").assertDoesNotExist()
        compose.onNodeWithText("列表名称").performTextReplacement("家庭有序列表")
        compose.onNodeWithText("创建").performClick()
        compose.waitUntilExactlyOneExists(hasText("播放全部"), 10000)
        compose.onNodeWithText("管理").performClick()
        compose.waitUntilExactlyOneExists(hasText("管理播放列表"), 5000)
        compose.onNodeWithText("本机自动离线").assertDoesNotExist()
    }

    @Test fun personalLoginDraftDoesNotSurviveRecreationOrBack() {
        fun enter() {
            compose.waitUntilExactlyOneExists(hasText("登录个人账号") and isEnabled(), 10_000)
            compose.onNodeWithText("登录个人账号").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("登录密码"), 5_000)
        }
        fun fill(label: String, value: String) =
            compose.onNodeWithText(label).performScrollTo().performTextReplacement(value)
        fun assertEmpty() {
            fill("VPS 地址", "https://test.invalid/")
            fill("OpenList 账号", "sample")
            compose.onNodeWithText("登录并启用个人账号").performScrollTo().assertIsNotEnabled()
        }
        enter()
        assertEmpty()
        fill("VPS 地址", "http://test.invalid/")
        fill("登录密码", java.util.UUID.randomUUID().toString())
        compose.onNodeWithText("VPS 地址必须以 https:// 开头。").assertExists()
        compose.onNodeWithText("登录并启用个人账号").performScrollTo().assertIsNotEnabled()
        fill("VPS 地址", "https://test.invalid/")
        compose.onNodeWithText("登录并启用个人账号").performScrollTo().assertIsNotEnabled()
        fill("登录密码", java.util.UUID.randomUUID().toString())
        fill("动态口令（可选）", "000000")
        compose.onNodeWithText("动态口令（可选）").performImeAction()
        compose.onNodeWithText("登录并启用个人账号").performScrollTo().assertIsEnabled()
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("登录密码"), 10_000)
        assertEmpty()
        fill("登录密码", java.util.UUID.randomUUID().toString())
        back()
        enter()
        assertEmpty()
    }

    @Test fun directAccountEntryOnPhoneAndCarDoesNotOpenPairing() {
        var firstResult: String? = null
        for ((layout, size) in listOf(LayoutMode.PHONE to DpSize(320.dp, 640.dp),
            LayoutMode.CAR to DpSize(960.dp, 540.dp), LayoutMode.CAR to DpSize(720.dp, 1024.dp))) {
            show(layout, size, dark = layout == LayoutMode.CAR, scale = if (layout == LayoutMode.PHONE) 1.5f else 1f)
            compose.waitUntilExactlyOneExists(hasText("登录个人账号") and isEnabled(), 5_000)
            compose.onNodeWithText("登录个人账号").performScrollTo().assertIsEnabled().performClick()
            compose.onNodeWithText("个人账号").assertIsDisplayed()
            compose.onNodeWithContentDescription("设备配对二维码").assertDoesNotExist()
            compose.waitUntilExactlyOneExists(hasText("登录密码"), 5_000)
            // 所有布局都按系统回环能力选网。当前窗口尺寸不得改变检测结论。
            if (com.blitz.core.nas.BuildConfig.EASYTIER_PACKAGED && "arm64-v8a" in android.os.Build.SUPPORTED_ABIS) {
                val result = hasText("回环网卡绑定", substring = true)
                compose.waitUntilExactlyOneExists(result, 5_000)
                val message = compose.onNode(result).performScrollTo().assertIsDisplayed()
                    .fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
                if (firstResult == null) firstResult = message
                org.junit.Assert.assertEquals(firstResult, message)
            } else {
                compose.onNodeWithText("回环网卡", substring = true).assertDoesNotExist()
            }
            for (field in listOf("VPS 地址", "OpenList 账号", "设备名称", "登录密码", "动态口令（可选）", "登录并启用个人账号")) {
                compose.onNodeWithText(field).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            }
            back()
            selected("短视频")
            compose.onNodeWithText("网盘配置").performScrollTo().performClick()
            compose.onNodeWithText("个人账号").performScrollTo().assertIsEnabled().performClick()
            compose.onNodeWithText("个人账号").assertIsDisplayed()
            back()
            compose.onNodeWithText("手机扫码配置").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("普通账号").performScrollTo().assertIsDisplayed()
            back()
            selected("短视频")
        }
    }

    @Test fun phoneFirstSetupReturnsToOriginalTab() {
        show(LayoutMode.PHONE, DpSize(360.dp, 800.dp), dark = false)
        compose.onNodeWithText("全部").assertIsSelected()
        select("合集")
        compose.onNodeWithText("全部合集").assertIsDisplayed()
        compose.onNodeWithText("最近播放").assertIsDisplayed()
        compose.onNodeWithText("作者").assertDoesNotExist()
        compose.onNodeWithText("配置家庭 NAS").assertIsEnabled().performClick()
        compose.waitUntilExactlyOneExists(hasText("家庭 NAS"), 10_000)
        compose.onNodeWithText("只读账号").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("登录并保存").performScrollTo().assertIsDisplayed()
        back()
        selected("合集")
        select("家庭视频")
        compose.onNodeWithText("文件夹").assertIsDisplayed()
        compose.onNodeWithText("全部视频").assertIsDisplayed()
        compose.onNodeWithText("标签").assertDoesNotExist()
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNodeWithText("家庭 NAS").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("只读账号").performScrollTo().assertIsDisplayed()
        back()
        compose.onNodeWithText("网盘配置").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("单独配置家庭短视频、合集和家庭视频"), 5_000)
        compose.onNodeWithText("家庭 NAS").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("只读账号").performScrollTo().assertIsDisplayed()
        back()
        compose.waitUntilExactlyOneExists(hasText("单独配置家庭短视频、合集和家庭视频"), 5_000)
        back()
        compose.onNodeWithContentDescription("返回首页").performClick()
        selected("家庭视频")
        select("短视频")
        compose.onNodeWithText("作者").assertIsDisplayed()
        compose.onNodeWithText("已离线").assertIsDisplayed()
    }

    @Test fun carDarkSwipeAndSettingsReturn() {
        show(LayoutMode.CAR, DpSize(960.dp, 540.dp), dark = true)
        compose.onRoot().performTouchInput { swipeLeft() }
        selected("合集")
        compose.onNodeWithText("全部合集").assertIsDisplayed()
        compose.onRoot().performTouchInput { swipeLeft() }
        selected("家庭视频")
        compose.onNodeWithText("文件夹").assertIsDisplayed()
        compose.onNode(hasText("设置") or hasContentDescription("设置")).performClick()
        compose.onNodeWithText("家庭 NAS").performScrollTo().assertIsDisplayed()
        back()
        selected("家庭视频")
        compose.onRoot().performTouchInput { swipeRight() }
        selected("合集")
    }

    @Test fun largeTypeKeepsFamilyEntryReachable() {
        show(LayoutMode.PHONE, DpSize(320.dp, 640.dp), dark = true, scale = 1.5f)
        select("家庭视频")
        compose.onNodeWithText("配置家庭 NAS").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("登录并保存").performScrollTo().assertIsDisplayed()
        back()
        selected("家庭视频")
    }
}
