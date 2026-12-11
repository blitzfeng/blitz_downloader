package com.blitz.downloader.activity

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.blitz.downloader.dialog.TagEditDialogContent
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitz.downloader.viewmodel.TagEditDialogViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TagEditThresholdSpacingTest {
    @get:Rule val compose = createAndroidComposeRule<PreferenceLearningActivity>()

    @Test fun multipleThresholdsPackTogetherAndKeepTheirOwnActions() {
        val tags = listOf("纯欲", "小沟")
        var attribution: String? = null
        compose.runOnUiThread {
            compose.activity.setContent {
                BlitzTheme {
                    Column(Modifier.width(320.dp)) {
                        TagEditDialogContent(
                            allTags = tags + "夯",
                            currentTags = tags,
                            parentMap = emptyMap(),
                            aiSuggestionEnabled = true,
                            aiState = TagEditDialogViewModel.AiSuggestionState.Success(1, tags.toSet(), examinedThresholdTags = tags),
                            hasVideoFile = false,
                            onRequestAiSuggestion = {},
                            onPreviewVideo = {},
                            onConfirm = { _, _, _, _, _, positive -> attribution = positive },
                            onCancel = {},
                        )
                    }
                }
            }
        }
        val pureBelow = compose.onNodeWithContentDescription("标为略低 · 纯欲 × 夯")
        val subtleBelow = compose.onNodeWithContentDescription("标为略低 · 小沟 × 夯")
        assertEquals(pureBelow.getUnclippedBoundsInRoot().top, subtleBelow.getUnclippedBoundsInRoot().top)
        subtleBelow.performClick()
        compose.onNodeWithContentDescription("撤回略低 · 小沟 × 夯").assertExists()

        compose.onNodeWithText("夯").performClick()
        val pureTop = compose.onNodeWithText("纯欲 × 夯").getUnclippedBoundsInRoot().top
        val subtleTop = compose.onNodeWithText("小沟 × 夯").getUnclippedBoundsInRoot().top
        assertTrue(subtleTop > pureTop && subtleTop - pureTop <= 52.dp)
        compose.onNodeWithContentDescription("归因 · 小沟 × 夯").performClick()
        compose.onNodeWithContentDescription("取消归因 · 小沟 × 夯").assertExists()
        compose.onNodeWithText(compose.activity.getString(android.R.string.ok)).performClick()
        compose.runOnIdle { assertEquals("小沟", attribution) }
    }
}
