package com.blitz.downloader.activity

import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.ThresholdFrameChoice
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.data.db.TagThresholdExamples
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TagThresholdActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun checkOnlyDeletesAfterConfirmation() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName == "com.blitz.downloader.recoveryvalidation")
        val tag = "图片核对测试"
        val source = File.createTempFile("threshold-check-", ".mp4", app.cacheDir)
        val id = source.name
        val db = app.database
        try {
            instrument.context.assets.open("video-tap.mp4").use { input -> source.outputStream().use(input::copyTo) }
            val tagId = runBlocking {
                app.videoTagRepository.createTag(tag)
                val tagId = db.tagDao().getAllEntities().first { it.tagName == tag }.id
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = id, downloadType = "post",
                    userName = "测试", filePath = source.path))
                db.tagThresholdDao().saveExamples(TagThresholdExamples(tagId, id, "合成画面", "$id-missing", "缺图"))
                tagId
            }
            val choice = ThresholdFrameChoice(app, tagId, id, source)
            choice.select(500)
            val intent = android.content.Intent(app, TagThresholdActivity::class.java).putExtra("tag", tagId)
            ActivityScenario.launch<TagThresholdActivity>(intent).use {
                compose.waitUntil(10000) {
                    compose.onAllNodesWithText("普通标签 · $tag").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("规则与融合").assertExists()
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("检查门槛图"))
                compose.onNodeWithText("检查门槛图").performScrollTo().performClick()
                compose.waitUntil(20000) {
                    compose.onAllNodesWithText("已检查 1 张", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("核对待删除图片（0）").assertExists()
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("选入待删除列表"))
                compose.onNodeWithText("选入待删除列表").performScrollTo().performClick()
                compose.onNodeWithText("核对待删除图片（1）").performClick()
                compose.onNodeWithText("取消").performClick()
                assertEquals(500L, choice.time)
                assertTrue(choice.selection.excluded.isEmpty())
                compose.onNodeWithText("核对待删除图片（1）").performClick()
                compose.onNodeWithText("确认删除").performClick()
                compose.waitUntil(10000) {
                    compose.onAllNodesWithText("已删除 1 张", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                assertNull(choice.time)
                assertFalse(choice.selection.excluded.isEmpty())
                assertTrue(source.isFile)
            }
        } finally {
            runBlocking {
                app.videoTagRepository.deleteTag(tag)
                app.downloadedVideoRepository.deleteByAwemeId(id)
            }
            source.delete()
        }
    }

    @Test fun savesAndClearsCommonRulesFromTheOverview() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val original = AppSettings.getCommonThresholdRules(context)
        val rules = "关键表现须有清晰画面\n单帧偶然表现不足以达标"
        fun openEditor() {
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("通用门槛规则").fetchSemanticsNodes()
                    .any { SemanticsProperties.Disabled !in it.config }
            }
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("通用门槛规则"))
            compose.onNodeWithText("通用门槛规则").performClick()
        }
        fun save() {
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("保存规则"))
            compose.onNodeWithText("保存规则").performClick()
        }
        try {
            AppSettings.setCommonThresholdRules(context, "")
            ActivityScenario.launch(TagThresholdActivity::class.java).use {
                openEditor()
                compose.onNodeWithText("规则内容").performTextInput(rules)
                save()
            }
            ActivityScenario.launch(TagThresholdActivity::class.java).use {
                compose.onNodeWithText(rules).assertExists()
                openEditor()
                compose.onNodeWithText("规则内容").performTextClearance()
                save()
                compose.onNodeWithText("为所有「夯」判断设置共用条件").assertExists()
            }
            assertNull(AppSettings.getCommonThresholdRules(context))
        } finally {
            AppSettings.setCommonThresholdRules(context, original.orEmpty())
        }
    }

    @Test fun registeredThresholdPickersShowOnlyTheAppropriateTagCombination() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RecoveryValidationApp
        val tag = "门槛筛选界面测试"
        val prefix = "threshold-picker-fixture-"
        val videos = mapOf("upper" to "原刚达标", "lower" to "原略低", "positive" to "已打夯候选", "negative" to "尚未打夯候选", "other" to "只有夯候选")
        val file = File.createTempFile("threshold-ui-", ".mp4", app.cacheDir)
        fun waitFor(text: String, substring: Boolean = false) = compose.waitUntil(10_000) {
            compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
        try {
            runBlocking {
                app.videoTagRepository.createTag(tag)
                if (app.database.tagDao().getAllEntities().none { it.tagName == "夯" }) app.videoTagRepository.createTag("夯")
                val tagId = app.database.tagDao().getAllEntities().first { it.tagName == tag }.id
                for ((key, title) in videos) {
                    val id = prefix + key
                    app.database.downloadedVideoDao().insert(DownloadedVideoEntity(
                        awemeId = id, downloadType = "post", userName = "测试", desc = title, filePath = file.absolutePath,
                    ))
                    if (key != "other") app.videoTagRepository.addTag(id, tag)
                    if (key in setOf("upper", "positive", "other")) app.videoTagRepository.addTag(id, "夯")
                }
                app.database.tagThresholdDao().saveExamples(TagThresholdExamples(tagId, prefix + "upper", "稳定", prefix + "lower", "略弱"))
            }
            ActivityScenario.launch(TagThresholdActivity::class.java).use {
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithText("普通标签 · ", substring = true).fetchSemanticsNodes()
                        .any { SemanticsProperties.Disabled !in it.config }
                }
                compose.onNodeWithText("普通标签 · ", substring = true).performClick()
                compose.onNodeWithText(tag).performScrollTo().performClick()
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("编辑样例"))
                compose.onNodeWithText("编辑样例").performClick()
                waitFor("更换视频")
                compose.onAllNodesWithText("判断方式 · 具体原因",substring=true)[0].performScrollTo().performClick()
                compose.onNodeWithText("整体审美判断").performClick()
                waitFor("判断方式 · 整体审美判断",true)
                compose.onNodeWithText("审美备注（选填）").performScrollTo()
                waitFor("稳定")
                compose.onNodeWithText("审美备注（选填）").performTextClearance()
                compose.onNodeWithText("审美备注（选填）").performTextInput("少了自然感")
                waitFor("少了自然感")
                compose.onNodeWithContentDescription("更换刚达标样例视频").performScrollTo()
                compose.onNodeWithContentDescription("更换刚达标样例视频").performClick()
                waitFor("已打夯候选")
                compose.onNodeWithText("尚未打夯候选").assertDoesNotExist()
                compose.onNodeWithText("只有夯候选").assertDoesNotExist()
                compose.onNodeWithContentDescription("返回").performClick()
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("略低样例"))
                compose.onNodeWithContentDescription("更换略低样例视频").performScrollTo().performClick()
                waitFor("尚未打夯候选")
                compose.onNodeWithText("已打夯候选").assertDoesNotExist()
                compose.onNodeWithText("只有夯候选").assertDoesNotExist()
                compose.onNodeWithContentDescription("返回").performClick()
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("保存门槛样例"))
                compose.onNodeWithText("保存门槛样例").performClick()
                compose.waitUntil(15000) {
                    runBlocking {
                        val saved = app.database.tagThresholdDao().allExamples().firstOrNull { it.upperVideoId == prefix + "upper" }
                        saved?.upperReason == com.blitz.downloader.model.ThresholdBasis.overall("少了自然感")
                    }
                }
            }
        } finally {
            runBlocking {
                app.videoTagRepository.deleteTag(tag)
                for (key in videos.keys) {
                    app.videoTagRepository.removeTag(prefix + key, "夯")
                    app.downloadedVideoRepository.deleteByAwemeId(prefix + key)
                }
            }
            file.delete()
        }
    }
}
