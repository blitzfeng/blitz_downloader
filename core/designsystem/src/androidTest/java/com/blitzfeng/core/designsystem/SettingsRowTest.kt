package com.blitzfeng.core.designsystem

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsRowTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun enabledRowMergesLabelAndValueAndRespondsOnce() {
        var clicks = 0
        compose.setContent {
            BlitzTheme(BlitzLightColorScheme) {
                SettingsRow("布局模式", "自动") { clicks++ }
            }
        }
        compose.onNodeWithText("布局模式")
            .assertTextEquals("布局模式", "自动")
            .assertIsEnabled()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun disabledRowKeepsItsValueAndIgnoresTouch() {
        var clicks = 0
        compose.setContent {
            BlitzTheme(BlitzLightColorScheme) {
                SettingsRow("外观", "深色", enabled = false, selected = true) { clicks++ }
            }
        }
        compose.onNodeWithText("深色")
            .assertIsSelected()
            .assertIsNotEnabled()
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(0, clicks) }
    }
}
