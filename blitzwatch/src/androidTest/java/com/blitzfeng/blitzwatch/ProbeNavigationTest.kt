package com.blitzfeng.blitzwatch

import android.content.pm.ActivityInfo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.semantics.SemanticsProperties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ProbeNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun settings() {
        val action = hasContentDescription("设置") or hasText("设置")
        compose.waitUntilExactlyOneExists(action, 10_000)
        compose.onNode(action).performClick()
    }

    private fun open() {
        compose.onNodeWithText("设置").performTouchInput { longClick() }
        compose.waitUntilExactlyOneExists(hasText("首帧已显示"), 15_000)
        compose.waitUntilExactlyOneExists(hasText("暂停"), 10_000)
    }

    private fun position() = compose.onNodeWithTag("position").fetchSemanticsNode()
        .config[SemanticsProperties.Text].first().text.substringBefore(" ").toLong()

    @Test
    fun longPressRendersAndRetainsPausedItemAcrossRecreationThenExitsToEmptyHome() {
        settings()
        open()
        compose.onNodeWithContentDescription("下一条").performClick()
        compose.waitUntilExactlyOneExists(hasText("样片 2 / 3"), 10_000)
        compose.waitUntil(10_000) { position() in 500..2000 }
        compose.onNodeWithText("暂停").performClick()
        compose.waitUntilExactlyOneExists(hasText("播放"), 10_000)
        val paused = position()
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("首帧已显示"), 15_000)
        compose.onNodeWithText("样片 2 / 3").assertIsDisplayed()
        compose.onNodeWithText("播放").assertIsDisplayed()
        assertEquals(paused, position())
        compose.onNodeWithContentDescription("返回设置").performClick()
        compose.onNodeWithText("布局模式").assertIsDisplayed()
        compose.runOnIdle { assertNull(compose.activity.mediaController) }
        open()
        compose.onNodeWithText("样片 1 / 3").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithContentDescription("返回首页").performClick()
        compose.onNodeWithText("未配置", substring = true).assertIsDisplayed()
    }

    @Test
    fun explicitPortraitCanBeReleasedAndDisabledSteeringPersists() {
        settings()
        val portrait = compose.onNodeWithText("启动竖屏")
        val steering = compose.onNodeWithText("方向盘切换")
        portrait.performScrollTo().assertIsOff().performClick()
        compose.waitUntilExactlyOneExists(hasText("启动竖屏") and isOn(), 10_000)
        compose.runOnIdle { assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, compose.activity.requestedOrientation) }
        portrait.performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("启动竖屏") and isOff(), 10_000)
        steering.performScrollTo().assertIsOn().performClick()
        compose.waitUntilExactlyOneExists(hasText("方向盘切换") and isOff(), 10_000)
        compose.activityRule.scenario.recreate()
        compose.waitUntilExactlyOneExists(hasText("方向盘切换") and isOff(), 10_000)
        compose.runOnIdle { assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, compose.activity.requestedOrientation) }
        open()
        compose.runOnIdle { assertNull(compose.activity.mediaController) }
        compose.onNodeWithContentDescription("上一条").performClick()
        compose.onNodeWithText("样片 3 / 3").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回设置").performClick()
        steering.performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("方向盘切换") and isOn(), 10_000)
    }
}
