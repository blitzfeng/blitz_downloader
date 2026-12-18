package com.blitz.downloader.activity

import android.graphics.Color
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.data.VideoTagRepository
import com.blitz.downloader.data.AiPreferenceCases
import com.blitz.downloader.data.db.AiPreferenceRuleProfileEntity
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.llm.LlmProvider
import com.blitz.downloader.llm.PreferenceSummaryRequest
import com.blitz.downloader.llm.TagSuggestionRequest
import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.model.PreferenceLearningPolicy
import com.blitz.downloader.model.PreferenceManifest
import com.blitz.downloader.model.PreferenceRule
import com.blitz.downloader.model.PreferenceRuleCoverage
import com.blitz.downloader.model.PreferenceRuleOverride
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PreferenceLearningActivityTest {
    @get:Rule val compose = createAndroidComposeRule<PreferenceLearningActivity>()

    @Test fun copiesActiveVersionForManualEditsAndRollsBackWithoutLearning() {
        val app = compose.activity.application as RecoveryValidationApp
        val repository = app.aiPreferenceRepository
        val db = repository.db
        val videoId = "copy-draft-reference"
        val tag = TagEntity("草稿来源标签", id = 901_126)
        val rule = PreferenceRule("global", emptyList(), "模型规则原文", emptyList(), emptyList(),
            emptyList(), emptyList(), listOf("原学习节点"), listOf(videoId), true)
        val initial = "原版本的人工判断"
        val updated = "新草稿里的人工判断"
        fun click(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
        fun waitFor(text: String) = compose.waitUntil(10_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        fun openVersion(version: Long, status: String) {
            val label = "版本 $version · $status"
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
            click(label)
        }
        suspend fun currentRuleText() = checkNotNull(repository.context("新视频", listOf(tag), emptySet(), emptySet())).text
        try {
            val original = runBlocking {
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = videoId, downloadType = "post", userName = "测试"))
                db.tagDao().insert(tag)
                VideoTagRepository(app, db).addTagsAsUserEdit(listOf(videoId), listOf(tag.tagName))
                val sample = checkNotNull(repository.cases.get(videoId, listOf(tag)))
                val manifest = PreferenceManifest(listOf(sample.stamp(includeThreshold = false)),
                    AiPreferenceCases.tagFingerprints(listOf(tag)), PreferenceLearningPolicy.VERSION)
                val coverage = PreferenceRuleCoverage(listOf(videoId), listOf(videoId), emptyList(), emptyList(), emptyList())
                val version = repository.dao.saveProfile(AiPreferenceRuleProfileEntity(
                    runId = "prior-learning-run", status = "DRAFT", rulesJson = PreferenceJson.encode(listOf(rule)),
                    manifestJson = PreferenceJson.encode(manifest),
                    overridesJson = PreferenceJson.encode(mapOf(rule.scopeKey to PreferenceRuleOverride(text = initial, reviewed = true))),
                    coverageJson = PreferenceJson.encode(mapOf(rule.scopeKey to coverage)), createdAtMillis = 1, activatedAtMillis = null,
                ))
                assertTrue(repository.activate(version))
                checkNotNull(repository.dao.active())
            }
            val runsBefore = runBlocking { repository.observeRuns().first() }
            openVersion(original.version, "已启用")
            waitFor("复制为草稿")
            click("复制为草稿")
            waitFor("应用此草稿")
            val draft = runBlocking { repository.dao.usableProfiles().single { it.status == "DRAFT" } }
            assertEquals(original.copy(version = draft.version, status = "DRAFT", createdAtMillis = draft.createdAtMillis,
                activatedAtMillis = null), draft)

            waitFor(initial)
            click("编辑规则")
            compose.onNode(hasSetTextAction() and hasText(initial)).performTextReplacement(updated)
            click("保存修改")
            waitFor(updated)
            assertEquals(original, runBlocking { repository.dao.active() })
            assertTrue(runBlocking { currentRuleText().contains(initial) })

            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("应用此草稿"))
            click("应用此草稿")
            waitFor("版本 ${draft.version} · 已启用")
            assertEquals("ARCHIVED", runBlocking { repository.dao.profile(original.version)?.status })
            assertTrue(runBlocking { currentRuleText().contains(updated) })
            compose.onNodeWithContentDescription("返回").performClick()
            openVersion(original.version, "已归档")
            waitFor("回滚到此版本")
            click("回滚到此版本")
            waitFor("版本 ${original.version} · 已启用")
            compose.onNodeWithText("删除此版本").assertDoesNotExist()
            runBlocking {
                assertEquals(original.version, repository.dao.active()?.version)
                assertEquals("ARCHIVED", repository.dao.profile(draft.version)?.status)
                assertTrue(currentRuleText().contains(initial))
                assertEquals(runsBefore, repository.observeRuns().first())
            }

            compose.onNodeWithContentDescription("返回").performClick()
            openVersion(draft.version, "已归档")
            click("删除此版本")
            waitFor("删除版本 ${draft.version}？")
            compose.onNodeWithText("取消").performClick()
            assertEquals("ARCHIVED", runBlocking { repository.dao.profile(draft.version)?.status })
            click("删除此版本")
            compose.onNodeWithText("确认删除").performClick()
            waitFor("学习我的偏好")
            runBlocking {
                assertEquals(null, repository.review(draft.version))
                assertTrue(repository.observeProfiles().first().none { it.version == draft.version })
                assertEquals(original.version, repository.dao.active()?.version)
                assertTrue(currentRuleText().contains(initial))
                assertEquals(runsBefore, repository.observeRuns().first())
            }
        } finally {
            db.clearAllTables()
        }
    }

    @Test fun draftRuleEditorPrefillsSavesCancelsAndRestoresInPlace() {
        val repository = (compose.activity.application as RecoveryValidationApp).aiPreferenceRepository
        val db = repository.db
        val rule = PreferenceRule("global", emptyList(), "原判断依据", listOf("原支持"), listOf("原反例"),
            listOf("原替换条件"), listOf("原共存条件"), listOf("源节点"), listOf("案例一"), false)
        val originalJson = PreferenceJson.encode(listOf(rule))
        fun click(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
        fun waitFor(text: String) = compose.waitUntil(10_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        try {
            val version = runBlocking { db.aiPreferenceDao().saveProfile(AiPreferenceRuleProfileEntity(
                runId = "direct-rule-edit-fixture", status = "DRAFT", rulesJson = originalJson, manifestJson = "{}",
                overridesJson = "{}", coverageJson = "{}", createdAtMillis = 1, activatedAtMillis = null,
            )) }
            waitFor("可用案例 0 · 有证据图 0")
            val entry = "版本 $version · 草稿"
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(entry))
            click(entry)
            waitFor(rule.criteria)
            compose.onNodeWithText("人工覆写").assertDoesNotExist()
            click("编辑规则")
            val criteria = compose.onNode(hasSetTextAction() and hasText(rule.criteria))
            criteria.assertExists().performTextReplacement("修改后的判断依据")
            compose.onNode(hasSetTextAction() and hasText("原共存条件")).performScrollTo().performTextReplacement("仅在两个特征都可见时共存")
            click("保存修改")
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("修改后的判断依据"))
            waitFor("修改后的判断依据")
            compose.onNodeWithText("共存条件 · 仅在两个特征都可见时共存").assertExists()
            compose.onNodeWithText("支持 · 原支持").assertExists()
            val saved = runBlocking { checkNotNull(repository.review(version)) }
            assertEquals(originalJson, saved.profile.rulesJson)
            assertEquals("修改后的判断依据", saved.overrides.getValue(rule.scopeKey).content?.criteria)

            click("编辑规则")
            compose.onNode(hasSetTextAction() and hasText("修改后的判断依据")).performTextReplacement("取消的改动")
            click("取消")
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("修改后的判断依据"))
            waitFor("修改后的判断依据")

            click("编辑规则")
            click("恢复模型原文")
            compose.onNode(hasSetTextAction() and hasText(rule.criteria)).assertExists()
            click("保存修改")
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(rule.criteria))
            waitFor(rule.criteria)
            val restored = runBlocking { checkNotNull(repository.review(version)) }
            assertEquals(null, restored.overrides.getValue(rule.scopeKey).editedContent)
            assertEquals("DRAFT", restored.profile.status)
        } finally {
            db.clearAllTables()
        }
    }

    @Test fun ruleReviewShowsNamesFromAnExistingDraft() {
        val db = (compose.activity.application as RecoveryValidationApp).aiPreferenceRepository.db
        val labelNames = mapOf(3L to "清新", 4L to "甜妹", 7L to "活力", 10L to "衬衫", 11L to "马尾",
            15L to "自然", 19L to "俏皮", 20L to "自信", 26L to "成熟")
        val ids = labelNames.keys.joinToString("、")
        val names = labelNames.values.joinToString("、") { "「$it」" }
        val criteria = "至少 3 张图中表现稳定"
        val draft = PreferenceRule("tag", listOf(3), criteria, emptyList(), emptyList(),
            listOf("8与10常规互斥替换；3移除并添加13仅为个案"),
            listOf("可与${ids}及人工确认的标签共存", "同时确认8和10，但10的视觉依据不足"), emptyList(), emptyList(), false)
        val encoded = PreferenceJson.encode(listOf(draft))
        try {
            val version = runBlocking {
                labelNames.forEach { (id, name) -> db.tagDao().insert(TagEntity(name, id = id)) }
                db.tagDao().insert(TagEntity("黑丝", id = 8))
                db.tagDao().insert(TagEntity("元气", id = 13))
                db.aiPreferenceDao().saveProfile(AiPreferenceRuleProfileEntity(
                    runId = "rule-review-fixture", status = "DRAFT", rulesJson = encoded, manifestJson = "{}",
                    overridesJson = "{}", coverageJson = "{}", createdAtMillis = 1, activatedAtMillis = null,
                ))
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("可用案例 0 · 有证据图 0").fetchSemanticsNodes().isNotEmpty()
            }
            val entry = "版本 $version · 草稿"
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(entry))
            compose.onNodeWithText(entry).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(criteria).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("替换条件 · 「黑丝」与「衬衫」常规互斥替换；「清新」移除并添加「元气」仅为个案").assertExists()
            compose.onNodeWithText("共存条件 · 可与${names}及人工确认的标签共存、同时确认「黑丝」和「衬衫」，但「衬衫」的视觉依据不足").assertExists()
            assertEquals(encoded, runBlocking { db.aiPreferenceDao().profile(version)?.rulesJson })
        } finally {
            db.clearAllTables()
        }
    }

    @Test fun tagFilterSelectsCategoryAndItsChildren() {
        val app = compose.activity.application as BlitzApp
        val db = app.aiPreferenceRepository.db
        val category = "筛选测试穿搭"
        val child = "筛选测试衬衫"
        try {
            runBlocking {
                db.tagDao().insert(TagEntity(category, id = 901_124, categoryOnly = true))
                db.tagDao().insert(TagEntity(child, id = 901_125, parentTagName = category))
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("可用案例 0 · 有证据图 0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("排除学习标签").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("确认筛选").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasSetTextAction()).performTextInput(category)
            compose.onNodeWithText("$category（含子标签）").performClick()
            compose.onNodeWithText("确认筛选").performClick()
            compose.onNodeWithText("排除学习标签 · 已选 2 个").assertExists()
        } finally {
            runBlocking {
                val tagRepository = VideoTagRepository(app, db)
                tagRepository.deleteTag(child)
                tagRepository.deleteTag(category)
            }
        }
    }

    @Test fun previewRequiresConfigurationAndShowsDataBeforeConfirmation() {
        val app = compose.activity.application as RecoveryValidationApp
        val db = app.aiPreferenceRepository.db
        val previous = app.fixturePreferenceProvider
        val videoId = "test-preference-preview"
        val tag = "测试预览标签"
        try {
            assertToolbarClearsStatusBar("学习我的偏好")
            app.fixturePreferenceProvider = null
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("刷新概览"))
            compose.onNodeWithText("刷新概览").performScrollTo().performClick()
            compose.onNodeWithText("预览普通偏好学习").assertIsNotEnabled()
            compose.onNodeWithText("请在设置中启用 AI 建议并配置可用服务。").assertExists()

            app.fixturePreferenceProvider = object : LlmProvider {
                override val providerId = "fixture"
                override val modelId = "local"
                override suspend fun generateTagSuggestion(request: TagSuggestionRequest) = error("测试仅预览学习计划")
                override suspend fun summarizePreference(request: PreferenceSummaryRequest) = error("测试仅预览学习计划")
                override suspend fun testConnection() = Result.success("fixture")
            }
            runBlocking {
                db.downloadedVideoDao().insert(DownloadedVideoEntity(
                    awemeId = videoId, downloadType = "post", userName = "测试作者", desc = "预览文案",
                ))
                db.tagDao().insert(TagEntity(tag, id = 901_123))
                VideoTagRepository(app, db).addTagsAsUserEdit(listOf(videoId), listOf(tag))
            }
            compose.onNodeWithText("刷新概览").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("可用案例 1 · 有证据图 0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("可用案例 1 · 有证据图 0").performScrollTo()
            assertTextDrawnOnScreen("可用案例 1 · 有证据图 0")
            compose.onNodeWithText("预览普通偏好学习").performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("确认开始").fetchSemanticsNodes().isNotEmpty()
            }
            assertToolbarClearsStatusBar("确认学习计划")
            compose.onNodeWithText("将发送计划内的文案、标签、逐标签判断、已有视觉特征与证据图。确认后才会调用服务。").assertExists()
            captureIfRequested(app, "learning-plan.png")
            compose.onNodeWithText("返回概览").performClick()
            compose.onNodeWithText("确认开始").assertDoesNotExist()
        } finally {
            app.fixturePreferenceProvider = previous
            db.clearAllTables()
        }
    }

    private fun assertToolbarClearsStatusBar(title: String) {
        val statusBarHeight = compose.runOnIdle {
            ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                ?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars())?.top ?: 0
        }
        val titleTop = compose.onNodeWithText(title).fetchSemanticsNode().boundsInWindow.top
        assertTrue("标题顶部 $titleTop 应低于状态栏 $statusBarHeight", statusBarHeight > 0 && titleTop >= statusBarHeight)
        assertTextDrawnOnScreen(title)
    }

    private fun assertTextDrawnOnScreen(text: String) {
        val origin = compose.runOnIdle {
            IntArray(2).also { compose.activity.window.decorView.getLocationOnScreen(it) }
        }
        val bounds = compose.onNodeWithText(text).fetchSemanticsNode().boundsInWindow
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        // 检查合成后的实际屏幕，避免只有语义节点可见、画面却被不透明 View 覆盖。
        compose.waitUntil(timeoutMillis = 5_000) {
            val screenshot = automation.takeScreenshot() ?: return@waitUntil false
            try {
                val x0 = (bounds.left.toInt() + origin[0]).coerceIn(0, screenshot.width)
                val x1 = (bounds.right.toInt() + origin[0]).coerceIn(0, screenshot.width)
                val y0 = (bounds.top.toInt() + origin[1]).coerceIn(0, screenshot.height)
                val y1 = (bounds.bottom.toInt() + origin[1]).coerceIn(0, screenshot.height)
                (y0 until y1 step 3).any { y ->
                    (x0 until x1 step 3).count { x ->
                        val pixel = screenshot.getPixel(x, y)
                        Color.red(pixel) < 140 && Color.green(pixel) < 140 && Color.blue(pixel) < 140
                    } > 4
                }
            } finally {
                screenshot.recycle()
            }
        }
    }

    private fun captureIfRequested(app: BlitzApp, name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureLearningUi") != "true") return
        val screenshot = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(app.cacheDir, name).outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        screenshot.recycle()
    }
}
