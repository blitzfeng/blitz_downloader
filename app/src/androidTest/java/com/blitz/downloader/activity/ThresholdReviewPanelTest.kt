package com.blitz.downloader.activity

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.data.db.*
import com.blitz.downloader.data.*
import com.blitz.downloader.llm.providers.VideoFinding
import com.blitz.downloader.llm.providers.VideoMoment
import com.blitz.downloader.llm.OpenAiUsage
import com.blitz.downloader.model.PreferenceJson
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.ui.theme.BlitzTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ThresholdReviewPanelTest {
    @get:Rule val compose = createAndroidComposeRule<PreferenceLearningActivity>()

    @Test fun missingEvidenceRequiresExplicitVideoChoice() {
        val preview = StudyPreview("test",emptySet(),emptySet(),null,emptyList(),emptyList(),emptyList(),null,
            update=RuleUpdate(1,"测试","key",null,null,false,listOf("刚达标")))
        var chosen = false
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                BlitzTheme {
                    RuleUpdatePreview(preview,true,{ fail() },{ fail() },{ chosen = true },{})
                }
            }
        }
        compose.onNodeWithText("一键更新规则").assertDoesNotExist()
        compose.onNodeWithText("刚达标").assertIsDisplayed()
        assertFalse(chosen)
        compose.onNodeWithText("选择原片学习").performClick()
        compose.runOnIdle { assertTrue(chosen) }
    }

    @Test fun reviewFramesLocallyAndRestore() {
        val app=compose.activity.application as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        val db=app.database
        val files=listOf("video-tap.mp4","recovery-pattern.mp4").map { name ->
            java.io.File.createTempFile("local",".mp4",app.cacheDir).also { f ->
                InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { input -> f.outputStream().use { input.copyTo(it) } }
            }
        }
        val tag = "本地对照"
        val tags = app.videoTagRepository
        val node = files.first().name
        try {
            val source=runBlocking {
                tags.createTag(tag)
                if (db.tagDao().getAllEntities().none { it.tagName=="夯" }) tags.createTag("夯")
                val id=db.tagDao().getAllEntities().first { it.tagName==tag }.id
                files.forEach { f ->
                    db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId=f.name,downloadType="post",userName="测试",filePath=f.path))
                    tags.addTag(f.name,tag)
                }
                db.tagThresholdDao().saveExamples(TagThresholdExamples(id,node,"完整",files.last().name,"短暂"))
                val pair=ThresholdVideos(app,db).pair(id)
                val input=PreferenceJson.encode(VideoPlan(pair,"test"))
                val output=VideoFinding("动态","学习",mapOf("upper" to listOf(0,500),"lower" to listOf(0,500)),
                    listOf(VideoMoment("upper",500,"动作完整")),0,OpenAiUsage("fixture"))
                db.aiPreferenceDao().saveNode(AiPreferenceNodeEntity(node,node,"THRESHOLD_VIDEO",PreferenceJson.hash(input),input,"[]",
                    "SUCCEEDED",PreferenceJson.encode(output),null))
                pair
            }
            val picks=ApprovedFrames(app,source,"upper")
            val main=ThresholdFrameChoice(app,source.tag,node,files.first())
            compose.runOnUiThread {
                compose.activity.setContent {
                    BlitzTheme { Column { VideoFrameReview(source.tag,ThresholdVideo(node,tag,files.first(),null),"upper") } }
                }
            }
            compose.onNodeWithText("查看 AI 推荐").performClick()
            fun wait(text:String) = compose.waitUntil(15000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            wait("采纳")
            assertTrue(picks.picks.isEmpty())
            compose.onNodeWithText("采纳").performClick()
            wait("移除")
            assertEquals(1,picks.picks.size)
            assertNull(main.time)
            compose.onNodeWithText("移除").performClick()
            wait("采纳")
            compose.onNodeWithText("采纳").performClick()
            wait("移除")
            compose.onNodeWithText("恢复自动选图").performClick()
            wait("采纳")
            compose.onNodeWithText("忽略").performClick()
            compose.waitUntil(15000) { picks.ignored().isNotEmpty() }
            assertTrue(picks.picks.isEmpty())
        } finally {
            runBlocking {
                tags.deleteTag(tag)
                files.forEach { db.downloadedVideoDao().deleteByAwemeId(it.name); it.delete() }
            }
        }
    }

    @Test fun manualAndBatchShareOneDecisionWithoutWritingTags() {
        val app=compose.activity.application as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        val db=app.database
        val id=System.currentTimeMillis()
        val row=ThresholdVideoCheck(id,"local","batch",id,"属性","h",false,false,"请人工判断","动作能否持续")
        val dao=db.thresholdVideoDao()
        runBlocking {
            db.tagThresholdDao().saveExamples(TagThresholdExamples(id,"up","持续","down",com.blitz.downloader.model.ThresholdBasis.OVERALL_VALUE))
            dao.insert(row)
        }
        var choice: Boolean?=null
        var open=""
        compose.runOnUiThread {
            compose.activity.setContent {
                BlitzTheme {
                    Column {
                        BatchBorderlineList(setOf(id)) { open=it }
                        ThresholdReviewPanel(id) { _,positive -> choice=positive }
                    }
                }
            }
        }
        compose.waitUntil(15000) { compose.onAllNodesWithText("临界 · 属性",substring=true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("临界 1",substring=true).performClick()
        compose.onNodeWithText("属性 × 夯 · local",substring=true).performClick()
        compose.runOnIdle { assertEquals("local",open); assertNull(choice) }
        compose.onNodeWithText("临界 · 属性",substring=true).performClick()
        compose.waitUntil(10000) { compose.onAllNodesWithText("整体审美判断").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("具体原因 · 持续").assertExists()
        compose.onNodeWithText("达标").performClick()
        compose.runOnIdle { assertEquals(true,choice) }
        runBlocking {
            assertTrue(db.videoTagDao().getTagsForVideo("local").isEmpty())
            assertEquals("",dao.get(id)?.decision)
        }
        compose.onNodeWithText("临界 · 属性",substring=true).performClick()
        compose.onNodeWithText("跳过").performClick()
        compose.waitUntil(10000) { runBlocking { dao.get(id)?.decision=="跳过" } }
        runBlocking {
            assertNull(db.tagThresholdDao().judgment(id,"local"))
            assertFalse(dao.get(id)!!.reserved)
            db.tagThresholdDao().deleteExamples(id)
        }
        assertFalse(summaryForMode(listOf(row),false).contains("改判"))
        val auto=row.copy(automatic=true,reserved=true,answer="有效",verdict="略低",decision="达标")
        assertTrue(summaryForMode(listOf(row,auto,auto.copy(decision="跳过")),true).contains("改判 1/1"))
    }
}
