package com.blitzfeng.blitzwatch

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.data.LayoutMode
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.ui.WatchNavigation
import com.blitzfeng.blitzwatch.ui.WatchState
import com.blitzfeng.blitzwatch.ui.WatchTheme
import com.blitzfeng.blitzwatch.ui.resolve
import com.blitzfeng.core.designsystem.SettingsSwitchRow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class WatchShellTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val settings = hasText("设置") or hasContentDescription("设置")

    private fun openSettings() {
        compose.waitUntilExactlyOneExists(settings, 10_000)
        compose.onNode(settings).assertIsEnabled().assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithContentDescription("返回首页").assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    }

    private fun choose(label: String) {
        compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        compose.waitUntilExactlyOneExists(hasText(label) and isSelected(), 10_000)
    }

    private fun returnHome() {
        compose.onNodeWithContentDescription("返回首页").performClick()
        compose.onNodeWithText("全部").assertIsSelected()
    }

    @Test
    fun realPreferencesSurviveRecreationAndBothBackActions() {
        openSettings()
        choose("手机")
        choose("深色")
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("深色") and isSelected(), 10_000)
        compose.onNodeWithText("手机").assertIsSelected()
        returnHome()
        compose.onNodeWithContentDescription("搜索").assertIsNotEnabled()
        compose.onNodeWithText("播放列表").assertIsNotEnabled()
        compose.onNodeWithContentDescription("设置").performTouchInput { doubleClick() }
        choose("车机")
        choose("浅色")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("全部").assertIsSelected()
        compose.onNodeWithText("搜索").assertIsNotEnabled()
        compose.onNodeWithContentDescription("搜索").assertDoesNotExist()
        openSettings()
        compose.onNodeWithText("浅色").assertIsSelected()
        choose("跟随系统")
        choose("自动")
        returnHome()
    }

    @Test
    fun switchUsesOneToggleTargetAndHonorsDisabledState() {
        var checked by mutableStateOf(true)
        var enabled by mutableStateOf(true)
        var clicks = 0
        compose.runOnUiThread {
            compose.activity.setContent {
                WatchTheme(false) {
                    SettingsSwitchRow("方向盘切换", "测试", checked, enabled = enabled) {
                        clicks++
                        checked = it
                    }
                }
            }
        }
        compose.onAllNodes(isToggleable(), useUnmergedTree = true).assertCountEquals(1)
        val row = compose.onNodeWithText("方向盘切换")
        row.assertIsOn().assertHeightIsAtLeast(48.dp).performClick()
        row.assertIsOff()
        compose.runOnIdle { enabled = false }
        row.assertIsNotEnabled()
        assertEquals(1, clicks)
    }

    @Test
    fun rotationAndLargeTextKeepSettingsReachableInNarrowCarPreview() {
        var size by mutableStateOf(DpSize(320.dp, 640.dp))
        var dark by mutableStateOf(false)
        var preferences by mutableStateOf(WatchSettings(layout = LayoutMode.CAR))
        // 限制测试内容的窗口，不改变设备分辨率、系统外观或全局字体。
        compose.runOnUiThread {
            compose.activity.setContent {
                DeviceConfigurationOverride(
                    DeviceConfigurationOverride.ForcedSize(size) then DeviceConfigurationOverride.FontScale(1.6f),
                ) {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val display = preferences.resolve(maxWidth.value.toInt(), maxHeight.value.toInt(), dark)
                        WatchTheme(display.dark) {
                            WatchNavigation(
                                state = WatchState(preferences),
                                display = display,
                                onLayout = { preferences = preferences.copy(layout = it) },
                                onAppearance = { preferences = preferences.copy(appearance = it) },
                                portrait = preferences.startupPortrait ?: false,
                                onPortrait = { preferences = preferences.copy(startupPortrait = it) },
                                onSteering = { preferences = preferences.copy(steeringEnabled = it) },
                                retryRead = {},
                            )
                        }
                    }
                }
            }
        }
        openSettings()
        compose.onNodeWithText("方向盘切换").performScrollTo().assertIsOn().performClick()
        compose.onNodeWithText("启动竖屏").performScrollTo().assertIsOff().performClick()
        choose("跟随系统")
        compose.runOnIdle {
            size = DpSize(640.dp, 320.dp)
            dark = true
        }
        compose.onNodeWithText("车机").performScrollTo().assertIsSelected()
        compose.onNodeWithText("方向盘切换").performScrollTo().assertIsOff()
        compose.onNodeWithText("启动竖屏").performScrollTo().assertIsOn()
        compose.onNodeWithText("当前为车机布局 · 深色。设置仅保存在本机。").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { size = DpSize(320.dp, 640.dp) }
        choose("自动")
        returnHome()
        compose.onNodeWithContentDescription("设置").assertIsDisplayed()
        compose.onNodeWithContentDescription("搜索").assertIsNotEnabled()
    }
}
