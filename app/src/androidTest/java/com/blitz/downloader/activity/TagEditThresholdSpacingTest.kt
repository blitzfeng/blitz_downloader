package com.blitz.downloader.activity

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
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

    @Test fun largeFontKeepsActionsAndCancelsWithoutSaving() {
        var canceled=false
        compose.runOnUiThread {
            compose.activity.setContent {
                val density=androidx.compose.ui.platform.LocalDensity.current
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                    androidx.compose.ui.unit.Density(density.density,1.5f)) {
                    BlitzTheme {
                        com.blitz.downloader.dialog.AttributionDialog(
                            (1L..26L).associateWith { "属性$it" },
                            com.blitz.downloader.model.Attribution(),dismiss={ canceled=true }) { error("不应保存") }
                    }
                }
            }
        }
        compose.onNodeWithText("综合审美").performClick()
        compose.onNodeWithText("属性26").performScrollTo().performClick()
        compose.onNodeWithText("应用").assertIsDisplayed()
        compose.onNodeWithText("取消").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(canceled) }
    }

    @Test fun leadSelectorAndOptionalSupport() {
        val lead=com.blitz.downloader.model.CompositeScope.forLead(12)
        val tags=listOf(com.blitz.downloader.data.db.TagEntity("综合审美",id=-45),
            com.blitz.downloader.data.db.TagEntity("综合审美 · 性感主导",id=lead))
        var selected:Long?=null
        var attr:com.blitz.downloader.model.Attribution?=null
        compose.runOnUiThread {
            compose.activity.setContent {
                BlitzTheme {
                    val show=androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                    CompositeSettings(-45,tags,setOf(-45L),false) { selected=it.id; show.value=true }
                    if(show.value) com.blitz.downloader.dialog.AttributionDialog(
                        mapOf(12L to "性感",3L to "纯欲"),com.blitz.downloader.model.Attribution(),
                        dismiss={},lockedLead=12L) { attr=it }
                }
            }
        }
        compose.onNodeWithText("切换或新增",substring=true).performClick()
        compose.onNodeWithText("性感主导").performClick()
        compose.onNodeWithText("选择辅助属性").performClick()
        compose.onNodeWithText("纯欲").performClick()
        compose.onNodeWithText("应用").performClick()
        compose.runOnIdle {
            assertEquals(lead,selected)
            assertEquals(listOf("lead","support"),attr!!.members.map { it.role })
        }
    }

    @Test fun compositeAttributionCanBeSavedWithNoPercentage() {
        var result:com.blitz.downloader.model.Attribution?=null
        compose.runOnUiThread {
            compose.activity.setContent {
                BlitzTheme {
                    com.blitz.downloader.dialog.AttributionDialog(
                        mapOf(1L to "主属性",2L to "另一属性"),
                        com.blitz.downloader.model.Attribution(),dismiss={}) { result=it }
                }
            }
        }
        compose.onNodeWithText("综合审美").performClick()
        compose.onNodeWithText("主属性").performClick()
        compose.onNodeWithText("另一属性").performClick()
        compose.onNodeWithText("应用").performClick()
        assertEquals(listOf(1L,2L),result?.ids)
        assertTrue(result!!.members.all { it.percent==null })
    }

    @Test fun diagnosticActionSharesSingleVideoToolbar() {
        compose.runOnUiThread {
            compose.activity.setContent {
                BlitzTheme {
                    Column(Modifier.width(320.dp)) {
                        TagEditDialogContent(
                            allTags = listOf("蓝色"), currentTags = emptyList(), parentMap = emptyMap(),
                            aiSuggestionEnabled = true, hasVideoFile = true,
                            aiState = TagEditDialogViewModel.AiSuggestionState.Success(1, emptySet()),
                            onRequestAiSuggestion = {}, onPreviewVideo = {}, onCancel = {},
                            onConfirm = { _, _, _, _, _, _ -> },
                        )
                    }
                }
            }
        }
        val actions = listOf("AI 建议", "日志", "预览视频", "漏判诊断").map {
            compose.onNodeWithText(it).assertHasClickAction().getUnclippedBoundsInRoot()
        }
        assertTrue(actions.zipWithNext().all { (a,b) -> a.top == b.top && a.right <= b.left })
        val tag = compose.onNodeWithText("蓝色").getUnclippedBoundsInRoot()
        assertTrue(tag.top - actions.last().bottom <= 10.dp)
    }

    @Test fun longReviewUsesTheSameFullWidthBelowTheFirstResult() {
        val first = "首次判断内容"
        val second = "复查时结合原始画面的衣物颜色和裁剪细节进行判断。".repeat(6)
        compose.runOnUiThread {
            compose.activity.setContent {
                BlitzTheme {
                    Column(Modifier.width(280.dp)) {
                        DiagnosticComparison("穿搭", first, second, offline = false)
                    }
                }
            }
        }
        val before = compose.onNodeWithText(first).getUnclippedBoundsInRoot()
        val after = compose.onNodeWithText(second).getUnclippedBoundsInRoot()
        assertTrue(after.top > before.bottom)
        assertEquals(before.left, after.left)
        assertEquals(before.right, after.right)
        assertEquals(280f, (after.right - after.left).value, 1f)
        assertTrue(after.bottom - after.top > before.bottom - before.top)
    }

    @Test fun untouchedNearSuggestionIsNeitherCheckedNorDeclined() {
        var saved = false
        compose.runOnUiThread {
            compose.activity.setContent {
                BlitzTheme {
                    Column {
                        TagEditDialogContent(
                            allTags = listOf("舞蹈","夯"), currentTags = listOf("舞蹈"), parentMap = emptyMap(),
                            aiSuggestionEnabled = true,
                            aiState = TagEditDialogViewModel.AiSuggestionState.Success(823,
                                setOf("舞蹈","夯"), examinedThresholdTags=listOf("舞蹈"),needsThresholdReview=true),
                            hasVideoFile = false, onRequestAiSuggestion = {}, onPreviewVideo = {},
                            onConfirm = { tags, _, evaluated, _, below, _ ->
                                assertTrue("夯" !in tags && "夯" !in evaluated && below.isEmpty())
                                saved = true
                            }, onCancel = {},
                        )
                    }
                }
            }
        }
        compose.onNodeWithText(compose.activity.getString(android.R.string.ok)).performClick()
        compose.runOnIdle { assertTrue(saved) }
    }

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
