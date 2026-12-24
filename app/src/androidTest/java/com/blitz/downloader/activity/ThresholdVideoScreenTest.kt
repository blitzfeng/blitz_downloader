package com.blitz.downloader.activity

import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import com.blitz.downloader.model.CompositeScope
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.VideoSettings
import com.blitz.downloader.data.db.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ThresholdVideoScreenTest {
    @get:Rule val compose = createEmptyComposeRule()
    @Test fun previewListsBothClipsAndCancelKeepsVideoUnplanned() = preview(false)

    @Test fun excludedHistoryAllowsVideoButRequiresASelection() = preview(true)

    @Test fun videoGroupSelectionIsIndependentAndTracksIndividualRows() = preview(false, grouped = true)

    private fun preview(removeHistory: Boolean, grouped: Boolean = false) {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        val db=app.aiPreferenceRepository.db
        val fake=com.blitz.downloader.data.AiPreferenceLearningIntegrationTest.FakeProvider()
        app.fixturePreferenceProvider=object : com.blitz.downloader.llm.LlmProvider by fake {
            override val providerId = "openai"
        }
        val tag="视频学习验收"
        val samples = listOf("video-tap.mp4","video-tap.mp4","recovery-pattern.mp4","recovery-pattern.mp4").map { name ->
            java.io.File.createTempFile("synthetic",".mp4",app.cacheDir).also { file ->
                instrument.context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
            }
        }
        val repository=com.blitz.downloader.data.VideoTagRepository(app,db)
        AppSettings.setAiSuggestionEnabled(app,true)
        AppSettings.setOpenAiConfig(app,"fixture-only","gpt-6.1-terra")
        try {
            val tagId=runBlocking {
                repository.createTag(tag)
                if (db.tagDao().getAllEntities().none { it.tagName=="夯" }) repository.createTag("夯")
                val id=db.tagDao().getAllEntities().first { it.tagName==tag }.id
                samples.forEach { file ->
                    db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId=file.name,downloadType="post",userName="测试",filePath=file.path))
                    repository.addTag(file.name,tag)
                }
                db.tagThresholdDao().saveExamples(TagThresholdExamples(id,samples.first().name,"动作完整",samples.last().name,"动作短暂"))
                db.tagThresholdDao().saveLearningExamples(listOf(
                    TagThresholdLearningExample(id,samples[1].name,"UPPER_EXTRA",true,com.blitz.downloader.model.ThresholdBasis.OVERALL_VALUE),
                    TagThresholdLearningExample(id,samples[2].name,"EXCELLENT",true,""),
                ))
                if (grouped) {
                    // 让三个组使用相同原片，验证切换时按组隔离，同时忽略不可用的补充样例。
                    for (scope in listOf(CompositeScope.forLead(id), CompositeScope.KEY)) {
                        db.tagThresholdDao().saveExamples(TagThresholdExamples(scope, samples.first().name, "组内上侧",
                            samples.last().name, "组内下侧"))
                        db.tagThresholdDao().saveLearningExamples(listOf(
                            TagThresholdLearningExample(scope, samples[1].name, "UPPER_EXTRA", true, "组内补充"),
                            TagThresholdLearningExample(scope, "missing", "LOWER_EXTRA", true, ""),
                            TagThresholdLearningExample(scope, samples[2].name, "EXCELLENT", true, "组内优秀"),
                        ))
                    }
                }
                if (removeHistory) db.aiReferenceDao().setExcluded(samples.map { it.name },true,1)
                id
            }
            val intent=PreferenceLearningActivity.intent(app).putExtra("videoTag",tagId)
            ActivityScenario.launch<PreferenceLearningActivity>(intent).use {
                compose.waitUntil(30000) {
                    compose.onAllNodesWithText("确认上传并开始学习").fetchSemanticsNodes().isNotEmpty()
                }
                if (grouped) {
                    val partial = SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Indeterminate)
                    val ordinary = compose.onNodeWithText("$tag × 夯")
                    val lead = compose.onNodeWithText("${CompositeScope.title(tag)} × 夯")
                    val general = compose.onNodeWithText("${CompositeScope.NAME} × 夯")
                    ordinary.assert(partial)
                    general.assertIsOff()
                    lead.performScrollTo().assertIsOff().performClick()
                    lead.assertIsOn().assert(hasText("已选 4/4 · 取消全选"))
                    compose.onNodeWithText("已选 6 条原片 · 4 次视频请求").assertExists()
                    ordinary.performScrollTo().assert(partial).performClick()
                    ordinary.assertIsOn()
                    compose.onNodeWithText("已选 8 条原片 · 6 次视频请求").assertExists()
                    compose.onNodeWithText("具体原因 · 动作短暂").performScrollTo().performClick()
                    ordinary.assert(partial).assert(hasText("已选 3/4 · 全选本组"))
                    lead.performScrollTo().assertIsOn().performClick()
                    lead.assertIsOff()
                    compose.onNodeWithText("已选 3 条原片 · 3 次视频请求").assertExists()
                    general.performScrollTo().assertIsOff().performClick()
                    general.assertIsOn()
                    ordinary.assert(partial)
                    general.performClick()
                    ordinary.performScrollTo().performClick()
                    ordinary.assertIsOn().performClick()
                    compose.onNodeWithText("确认开始").assertIsNotEnabled()
                    compose.onNodeWithText("返回概览").performScrollTo().performClick()
                    runBlocking { assertTrue(db.aiPreferenceDao().observeRuns().first().isEmpty()) }
                    return@use
                }
                compose.onNodeWithText("动作完整",substring=true).assertExists()
                compose.onNodeWithText("动作短暂",substring=true).assertExists()
                compose.onNodeWithText("长期保存",substring=true).assertExists()
                compose.onNodeWithText("已选 2 条原片 · 1 次视频请求").assertExists()
                compose.onNodeWithText("按标签综合 · 1 次文字请求").assertExists()
                compose.onNodeWithText("AI 自主分析").performScrollTo().assertIsOff().performClick()
                compose.onNodeWithText("整体审美判断").performScrollTo().assertIsOff().performClick()
                compose.onNodeWithText("已选 4 条原片 · 3 次视频请求").assertExists()
                compose.onNodeWithText("具体原因 · 动作短暂").performScrollTo().performClick()
                compose.onNodeWithText("已选 3 条原片 · 3 次视频请求").assertExists()
                listOf("具体原因 · 动作完整","AI 自主分析","整体审美判断").forEach {
                    compose.onNodeWithText(it).performScrollTo().performClick()
                }
                val start = compose.onNodeWithText("确认开始").performScrollTo()
                compose.onNodeWithText("仅学习夯门槛视频",substring=true).assertExists()
                start.assertIsNotEnabled()
                compose.onNodeWithText("返回概览").performScrollTo().performClick()
                runBlocking {
                    assertTrue(db.aiPreferenceDao().observeRuns().first().isEmpty())
                    val repo = app.aiPreferenceRepository
                    val planner = com.blitz.downloader.data.StudyPlanner(repo)
                    val preview = planner.preview(setOf(com.blitz.downloader.model.StudyKind.VIDEO),emptySet())
                    val main = checkNotNull(preview.videos.single().plan)
                    val jobs = planner.confirm(preview,emptySet(),listOf(main))
                    com.blitz.downloader.data.PreferenceLearningRunner(repo,videoReader={
                        com.blitz.downloader.llm.providers.VideoFinding("原始观察","学习",emptyMap(),emptyList(),0,
                            com.blitz.downloader.llm.OpenAiUsage("fixture"))
                    }).run(jobs.first(),false,{false}) { _,_,_ -> }
                    val dao = db.aiPreferenceDao()
                    dao.saveRun(checkNotNull(dao.run(jobs.last())).copy(status="STALE",lastError="样例已更换"))
                }
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("清空过期任务"))
                compose.onNodeWithText("清空过期任务").performClick()
                compose.waitUntil(10000) { compose.onAllNodesWithText("清空过期任务").fetchSemanticsNodes().isEmpty() }
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("综合已有视频结果"))
                compose.onNodeWithText("综合已有视频结果").performClick()
                compose.waitUntil(30000) {
                    compose.onAllNodesWithText("确认综合提炼").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("确认上传并开始学习").assertDoesNotExist()
                compose.onNodeWithText("确认综合提炼").assertIsEnabled()
                compose.onNodeWithText("视觉增强提炼").performScrollTo().performClick()
                compose.onNodeWithText("确认发送门槛图并提炼").assertExists()
                compose.onNodeWithText("视觉增强提炼").performScrollTo().performClick()
                compose.onNodeWithText("确认综合提炼").assertIsEnabled()
                compose.onNodeWithText("$tag × 夯").performScrollTo().performClick()
                compose.onNodeWithText("确认综合提炼").assertIsNotEnabled()
                compose.onNodeWithText("返回概览").performScrollTo().performClick()
            }
        } finally {
            app.fixturePreferenceProvider=null
            db.clearAllTables()
            samples.forEach { it.delete() }
            assertEquals(0,fake.calls)
            AppSettings.setOpenAiConfig(app,"","gpt-6.1-terra")
            AppSettings.setAiSuggestionEnabled(app,false)
        }
    }

    @Test fun defaultManualCancelAndRevoke() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        AppSettings.setAiSuggestionEnabled(app,true)
        AppSettings.setOpenAiConfig(app,"fixture-one","gpt-6.1-terra")
        VideoSettings.set(app,false,3)
        try {
            ActivityScenario.launch(TagThresholdActivity::class.java).use {
                val toggle = hasContentDescription("自动复核开关")
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(toggle)
                compose.onNodeWithText("敏感").performScrollTo().performClick()
                assertEquals(2,VideoSettings.mode(app).radius)
                compose.onNodeWithText("均衡").performClick()
                assertEquals(1,VideoSettings.mode(app).radius)
                compose.onNode(toggle).performScrollTo().assertIsOff().performClick()
                compose.onNodeWithText("门槛主视频 · 长期保存").assertExists()
                compose.onNodeWithText("当前待复核作品 · 用完即删").assertExists()
                compose.onNodeWithText("当前作品会在上传后 1 小时自动过期",substring=true).assertExists()
                val minus = compose.onNodeWithContentDescription("减少每批复核条数")
                val plus = compose.onNodeWithContentDescription("增加每批复核条数")
                val count = compose.onNodeWithText("每批最多 3 条")
                count.performScrollTo()
                compose.waitForIdle()
                val center = count.fetchSemanticsNode().boundsInRoot.center.y
                for (button in listOf(minus, plus)) {
                    assertEquals(center, button.fetchSemanticsNode().boundsInRoot.center.y, 1f)
                }
                minus.performClick()
                minus.performClick()
                minus.assertIsNotEnabled()
                compose.onNodeWithText("每批最多 1 条").assertExists()
                plus.performClick()
                compose.onNodeWithText("每批最多 2 条").assertExists()
                compose.onNodeWithText("取消").performClick()
                assertEquals(3, VideoSettings.mode(app).limit)
                assertFalse(VideoSettings.mode(app).auto)
                compose.onNode(toggle).performClick()
                plus.performScrollTo().performClick()
                compose.onNodeWithText("每批最多 4 条").assertExists()
                compose.onNodeWithText("同意并开启").performClick()
                compose.waitForIdle()
                assertTrue(VideoSettings.mode(app).auto)
                assertEquals(4,VideoSettings.mode(app).limit)
                AppSettings.setOpenAiConfig(app,"fixture-two","gpt-6.1-terra")
                assertFalse(VideoSettings.mode(app).auto)
            }
        } finally {
            AppSettings.setOpenAiConfig(app,"","gpt-6.1-terra")
            AppSettings.setAiSuggestionEnabled(app,false)
        }
    }
}
