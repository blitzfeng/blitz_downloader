package com.blitz.downloader.data

import androidx.room.withTransaction
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.activity.BatchTagReviewActivity
import com.blitz.downloader.cloud.CloudStore
import com.blitz.downloader.cloud.BackupPolicy
import com.blitz.downloader.cloud.BackupTarget
import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.TagCandidate
import com.blitz.downloader.viewmodel.BatchTagReviewViewModel
import com.blitz.downloader.viewmodel.BatchThresholdBelowNote
import com.google.gson.Gson
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Run on a disposable emulator: seeds the app's database, with no paid AI requests. */
@RunWith(AndroidJUnit4::class)
class BatchTagReviewIntegrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val db get() = BlitzApp.instance.database
    private var scenario: ActivityScenario<BatchTagReviewActivity>? = null
    private lateinit var vm: BatchTagReviewViewModel
    private val gson = Gson()

    private fun video(id: String, edits: Int = 0, media: String = "video") =
        DownloadedVideoEntity(awemeId = id, downloadType = "post", userName = id, tagEditCount = edits, mediaType = media)

    @Before fun setup() = runBlocking {
        db.clearAllTables()
        db.tagDao().insert(TagEntity(tagName = "review-a", id = 901))
        db.tagDao().insert(TagEntity(tagName = "review-b", id = 902))
    }

    @After fun cleanup() { scenario?.close(); db.clearAllTables() }

    private fun seed(allFailed: Boolean = false, reason: String? = null, analysisUuid: String? = null) = runBlocking {
        val videos = listOf(video("success"), video("failure"), video("empty"), video("edited", 1), video("image", media = "image"))
        videos.forEach { db.downloadedVideoDao().insert(it) }
        val batchId = db.downloadBatchDao().insert(DownloadBatchEntity(createdAtMillis = 1, awemeIds = videos.joinToString("|") { it.awemeId }))
        db.batchAnalysisDao().saveSession(BatchAnalysisSessionEntity("session", 1, batchId.toString(), finished = true))
        db.batchAnalysisDao().saveItems(videos.take(3).mapIndexed { index, v ->
            BatchAnalysisItemEntity("session", v.awemeId, index, gson.toJson(v),
                if (allFailed || v.awemeId == "failure") "failed" else "succeeded",
                error = if (allFailed || v.awemeId == "failure") "测试网络错误" else "",
                analysisId = if (!allFailed && v.awemeId == "success") 100L else null,
                suggestedTags = if (!allFailed && v.awemeId == "success") "review-a|review-b" else "")
        })
        if (!allFailed) {
            val suggestion = if (reason == null) "901:0.9|902:0.8" else SuggestedTagCodec.encode(listOf(
                TagCandidate(901, .9f, changeReason = reason, thresholdTagId = 902),
                TagCandidate(902, .8f),
            ))
            db.videoAiAnalysisDao().insert(VideoAiAnalysisEntity(id = 100, awemeId = "success", provider = "test", model = "test",
                profileVersion = 1, suggestedTagIds = suggestion, succeeded = true, createdAtMillis = 1, analysisUuid = analysisUuid))
            db.aiTagSuggestionPendingDao().upsert(AiTagSuggestionPendingEntity("success", 100, "review-a|review-b", 1))
        }
    }

    private fun open() {
        scenario = ActivityScenario.launch(BatchTagReviewActivity::class.java)
        scenario!!.onActivity { vm = ViewModelProvider(it)[BatchTagReviewViewModel::class.java] }
        compose.waitUntil(10_000) { !vm.uiState.value.isLoading && vm.uiState.value.analysisItems.isNotEmpty() }
    }

    private fun act(action: (BatchTagReviewViewModel) -> Unit) {
        scenario!!.onActivity { action(vm) }
        compose.waitUntil(10_000) { vm.uiState.value.busyAction == null }
        compose.waitForIdle()
    }

    private fun seedExclusiveRules() = runBlocking {
        db.tagDao().insert(TagEntity("exclusive", id = 903, isExclusive = true))
        db.tagDao().updateParentTagName("review-a", "exclusive")
        db.tagDao().updateParentTagName("review-b", "exclusive")
        db.tagDao().updateEnableAi("review-b", false)
    }

    @Test fun manualModifierLetsUserChooseExplicitAttribution() {
        seed()
        runBlocking {
            db.tagDao().insert(TagEntity("夯", id = 903))
            db.tagDao().insert(TagEntity("颜值", id = 904))
            BlitzApp.instance.videoTagRepository.addTag("failure", "颜值")
            BlitzApp.instance.videoTagRepository.addTag("empty", "颜值")
            BlitzApp.instance.videoTagRepository.addTag("empty", "review-b")
        }
        open()
        act { it.skipGroup("review-a") }
        act { it.skipGroup("review-b") }

        fun editVideo(id: String) {
            compose.onNodeWithTag("review_list").performScrollToNode(hasTestTag("review_all_$id"))
            compose.onNode(hasText("修改标签") and hasAnyAncestor(hasTestTag("review_all_$id"))).performClick()
            compose.onNodeWithTag("review_quick_tags").performScrollToNode(hasTestTag("review_quick_tag_夯"))
            compose.onNodeWithTag("review_quick_tag_夯").performClick()
        }

        editVideo("failure")
        compose.onNodeWithText("夯归因",substring=true).performClick()
        compose.onNodeWithText("单属性").performClick()
        compose.onNodeWithTag("attribution_member_904").performClick()
        compose.onNodeWithText("应用").performClick()
        compose.onNodeWithText("单属性 · 颜值",substring=true).assertExists()
        compose.onNodeWithText("保存").performClick()
        compose.waitUntil(10_000) { vm.uiState.value.thresholdAttributions["failure"] == 904L }

        editVideo("empty")
        compose.onNodeWithText("夯归因",substring=true).performClick()
        compose.onNodeWithText("单属性").performClick()
        compose.onNodeWithTag("attribution_member_902").performClick()
        compose.onNodeWithText("应用").performClick()
        compose.onNodeWithText("单属性 · review-b",substring=true).assertExists()
        compose.onNodeWithText("保存").performClick()
        compose.waitUntil(10_000) { vm.uiState.value.thresholdAttributions["empty"] == 902L }
        runBlocking {
            assertTrue(db.tagThresholdDao().judgment(904, "failure")!!.positive)
            assertTrue(db.tagThresholdDao().judgment(902, "empty")!!.positive)
            assertNull(db.tagThresholdDao().judgment(904, "empty"))
        }
    }

    @Test fun nearPositiveRequiresConfirmationAndSupportsOverallFeedbackAndUndo() {
        seed()
        val id=runBlocking {
            db.tagDao().insert(TagEntity("夯",id=903))
            BlitzApp.instance.videoTagRepository.addTag("success","review-a")
            val item=db.batchAnalysisDao().items("session").first { it.awemeId=="success" }
            val audit=com.blitz.downloader.llm.providers.BorderlineProtocol.evaluate(
                listOf(com.blitz.downloader.llm.Borderline(901,"相当","审美",listOf(0),0,"aesthetic")),
                mapOf(901L to "review-a"),903,setOf(901L),listOf(TagCandidate(903,.8f,thresholdTagId=901)),1,1)
            val result=db.videoAiAnalysisDao().insert(VideoAiAnalysisEntity(
                awemeId="success",provider="openai",model="fixture",profileVersion=1,
                suggestedTagIds=SuggestedTagCodec.encode(listOf(TagCandidate(903,.8f,changeReason="接近",thresholdTagId=901))),
                succeeded=true,createdAtMillis=2,examinedThresholdTagIds="901",
                thresholdAudit=com.blitz.downloader.model.PreferenceJson.encode(audit)))
            db.thresholdVideoDao().insert(com.blitz.downloader.data.db.ThresholdVideoCheck(result,"success","session",901,
                "review-a","",false,false,"请人工判断","接近"))
            db.batchAnalysisDao().saveItems(listOf(item.copy(analysisId=result,suggestedTags="夯")))
            db.aiTagSuggestionPendingDao().upsert(AiTagSuggestionPendingEntity("success",result,"夯",2))
            result
        }
        open()
        assertTrue(vm.uiState.value.groups.single { it.tagName=="夯" }.selectedAwemeIds.isEmpty())
        compose.onNodeWithTag("review_list").performScrollToNode(hasText("整体审美未达标"))
        compose.onNodeWithText("整体审美未达标").performClick()
        compose.waitUntil(10000) { vm.uiState.value.thresholdBelowNotes["success"]!=null }
        assertNull(runBlocking { db.tagThresholdDao().judgment(901,"success") })
        act { it.confirmGroup("夯") }
        runBlocking {
            assertEquals(com.blitz.downloader.model.ThresholdBasis.OVERALL_VALUE,db.tagThresholdDao().judgment(901,"success")?.reason)
            assertEquals("略低",db.thresholdVideoDao().get(id)?.decision)
            assertNotNull(db.videoAiAnalysisDao().getById(id)?.thresholdChoice)
        }
        act { it.undoGroup("夯") }
        runBlocking {
            assertNull(db.tagThresholdDao().judgment(901,"success"))
            assertNull(db.videoAiAnalysisDao().getById(id)?.thresholdChoice)
            assertEquals("",db.thresholdVideoDao().get(id)?.decision)
        }
    }

    @Test fun cancelingModifierOnlyCreatesAnAttributedNegativeWhenAReasonIsConfirmed() {
        seed()
        val reason = "笑容只在一张画面出现，表情证据不足"
        runBlocking {
            db.tagDao().insert(TagEntity("夯", id = 903))
            BlitzApp.instance.videoTagRepository.addTag("success", "review-a")
            val item = db.batchAnalysisDao().items("session").first { it.awemeId == "success" }
            val id = db.videoAiAnalysisDao().insert(VideoAiAnalysisEntity(
                awemeId = "success", provider = "test", model = "test", profileVersion = 1,
                suggestedTagIds = SuggestedTagCodec.encode(listOf(TagCandidate(903, .9f,
                    changeReason = "模拟建议", thresholdTagId = 901))), succeeded = true, createdAtMillis = 2,
                examinedThresholdTagIds = "901",
            ))
            db.batchAnalysisDao().saveItems(listOf(item.copy(analysisId = id, suggestedTags = "夯")))
            db.aiTagSuggestionPendingDao().upsert(AiTagSuggestionPendingEntity("success", id, "夯", 2))
        }
        open()
        act { it.toggleVideoSelection("夯", "success") }
        assertNull(runBlocking { db.tagThresholdDao().judgment(901, "success") })
        act { it.saveThresholdBelowNote("success", BatchThresholdBelowNote(901, "待重新选择")) }
        act { it.toggleVideoSelection("夯", "success") }
        assertNull(vm.uiState.value.thresholdBelowNotes["success"])
        act { it.toggleVideoSelection("夯", "success") }

        compose.onNodeWithTag("review_list").performScrollToNode(hasText("填写略低原因"))
        compose.onNodeWithText("填写略低原因").performClick()
        compose.onNodeWithText("具体原因").performTextInput(reason)
        compose.onNodeWithText("保存原因").performClick()
        compose.waitUntil(10_000) { vm.uiState.value.thresholdBelowNotes["success"]?.reason == reason }
        assertNull(runBlocking { db.tagThresholdDao().judgment(901, "success") })
        scenario?.close()
        open()
        assertEquals(reason, vm.uiState.value.thresholdBelowNotes["success"]?.reason)

        act { it.confirmGroup("夯") }
        val saved = runBlocking { db.tagThresholdDao().judgment(901, "success") }
        assertNotNull(saved)
        assertFalse(saved!!.positive)
        assertEquals(reason, saved.reason)
        val belowAction = hasText("查看略低原因") and hasAnyAncestor(hasTestTag("review_all_success"))
        compose.onNodeWithTag("review_list").performScrollToNode(belowAction)
        val card = compose.onNodeWithTag("review_all")
        File(BlitzApp.instance.filesDir, "batch-review-compact-actions.png").outputStream().use { output ->
            card.captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)
        }
        compose.onNode(belowAction).performClick()
        compose.onNodeWithText(reason).assertIsDisplayed()
        compose.onNodeWithText("关闭").performClick()
        act { it.undoGroup("夯") }
        assertNull(runBlocking { db.tagThresholdDao().judgment(901, "success") })
    }

    // 仅在独立验证包里观察真实队列。锁住传输阶段，不配置账号或连接网盘。
    private fun withBackupQueue(test: (CloudStore) -> Unit) = runBlocking<Unit> {
        val app = BlitzApp.instance
        check(app.packageName.endsWith(".recoveryvalidation"))
        val store = CloudStore(app)
        val previous = BackupPolicy.selected(app)
        CloudStore.transfer.lock()
        try {
            BackupPolicy.select(app, BackupTarget.VPS)
            store.save(null)
            store.prefs.edit().putString("generation", "review-test")
                .putBoolean("tagBackup", true).putBoolean("paused", false).commit()
            test(store)
        } finally {
            scenario?.close()
            store.save(null)
            BackupPolicy.select(app, previous)
            CloudStore.transfer.unlock()
        }
    }

    @Test fun tagBackupRunsOnceOnExitAfterMultipleReviewEdits() = withBackupQueue { store ->
        fun requests() = store.prefs.getLong("request", 0)
        seed()
        open()
        act { it.confirmGroup("review-a") }
        act { it.confirmGroup("review-b") }
        act { it.undoGroup("review-b") }
        act { it.saveSingleVideoTags("failure", listOf("review-a")) }
        assertEquals(listOf("review-a"), runBlocking { db.videoTagDao().getTagsForVideo("failure") })
        scenario!!.recreate()
        scenario!!.moveToState(Lifecycle.State.CREATED)
        scenario!!.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        assertEquals(0L, requests())
        scenario!!.close()
        compose.waitUntil(10_000) { requests() > 0 }
        assertEquals(1L, requests())
        assertFalse(store.prefs.getBoolean("manual", true))

        // 其他页面的普通标签编辑不受批量分析页影响。
        runBlocking { BlitzApp.instance.videoTagRepository.setTagsAsUserEdit("failure", listOf("review-b")) }
        compose.waitUntil(10_000) { requests() > 1 }
        assertEquals(2L, requests())
    }

    @Test fun noBackupAfterUnchangedOrRolledBackReview() = withBackupQueue { store ->
        seed()
        open()
        act { it.saveSingleVideoTags("failure", emptyList()) }
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_review BEFORE INSERT ON video_tags BEGIN SELECT RAISE(ABORT, 'injected failure'); END")
        try {
            act { it.confirmGroup("review-a") }
            assertFalse(vm.uiState.value.groups.first { it.tagName == "review-a" }.isProcessed)
        } finally { db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_review") }
        scenario!!.close()
        assertEquals(0L, store.prefs.getLong("request", 0))
    }

    @Test fun closingDuringSaveIncludesTheLastTagEdit() = withBackupQueue { store ->
        seed()
        open()
        scenario!!.onActivity {
            vm.saveSingleVideoTags("failure", listOf("review-b"))
            it.finish()
        }
        compose.waitUntil(20_000) { scenario!!.state == Lifecycle.State.DESTROYED && vm.uiState.value.busyAction == null }
        assertEquals(listOf("review-b"), runBlocking { db.videoTagDao().getTagsForVideo("failure") })
        compose.waitUntil(10_000) { store.prefs.getLong("request", 0) > 0 }
        assertEquals(1L, store.prefs.getLong("request", 0))
    }

    @Test fun validation_automaticallyMarksAfterConfirmationAndRechecksAfterSave() {
        seed(); seedExclusiveRules(); open()
        compose.onNodeWithTag("review_validate").assertIsNotEnabled()
        assertFalse(vm.uiState.value.canValidateTags)
        act { it.validateTags() }
        assertTrue(vm.uiState.value.conflictingVideoIds.isEmpty())
        compose.waitUntil(10_000) { vm.uiState.value.groups.size == 2 }
        act { it.confirmGroup("review-a") }
        assertFalse(vm.uiState.value.isReviewCompleted)
        assertTrue(vm.uiState.value.conflictingVideoIds.isEmpty())
        act { it.confirmGroup("review-b") }
        assertEquals(setOf("success"), vm.uiState.value.conflictingVideoIds)
        act { it.saveSingleVideoTags("failure", listOf("review-a", "review-b")) }
        compose.onNodeWithTag("review_validate").assertIsEnabled()
        compose.waitUntil(10_000) { vm.uiState.value.busyAction == null && vm.uiState.value.conflictingVideoIds.size == 2 }
        assertEquals(setOf("success", "failure"), vm.uiState.value.conflictingVideoIds)
        val conflict = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "标签冲突")
        compose.onNodeWithTag("review_list").performScrollToNode(hasTestTag("review_all"))
        compose.onNodeWithTag("review_all_success").assert(conflict)
        compose.onNodeWithTag("review_all_failure").assert(conflict)
        screenshot("validation-conflicts")
        compose.onNodeWithTag("review_list").performScrollToNode(hasTestTag("review_failed"))
        compose.onNodeWithTag("review_failed_failure").assert(conflict)
        val editCount = runBlocking { db.downloadedVideoDao().getByAwemeId("success")!!.tagEditCount }
        val feedbackCount = runBlocking { db.videoTagFeedbackDao().countByAwemeId("success") }
        act { it.validateTags(); it.validateTags() }
        runBlocking {
            assertEquals(editCount, db.downloadedVideoDao().getByAwemeId("success")!!.tagEditCount)
            assertEquals(feedbackCount, db.videoTagFeedbackDao().countByAwemeId("success"))
        }
        act { it.saveSingleVideoTags("success", listOf("review-a")) }
        assertEquals("保存成功后自动重新校验", setOf("failure"), vm.uiState.value.conflictingVideoIds)
        compose.onNodeWithTag("review_list").performScrollToNode(hasTestTag("review_all"))
        compose.onNodeWithTag("review_all_success").assert(conflict.not())
        screenshot("validation-corrected")
        // 标签配置变更后，包含已编辑视频的校验范围也应读取最新规则。
        runBlocking { db.tagDao().updateIsExclusive("exclusive", false) }
        act { it.validateTags() }
        assertTrue(vm.uiState.value.conflictingVideoIds.isEmpty())
    }

    @Test fun validation_waitsForFinalSkippedGroupAndDoesNotMutateTags() {
        seed(); seedExclusiveRules(); open()
        act { it.saveSingleVideoTags("failure", listOf("review-a", "review-b")) }
        assertFalse(vm.uiState.value.isReviewCompleted)
        assertTrue("尚有待处理组时不提前自动校验", vm.uiState.value.conflictingVideoIds.isEmpty())
        val edits = runBlocking { db.downloadedVideoDao().getByAwemeId("failure")!!.tagEditCount }
        act { it.confirmGroup("review-a") }
        assertTrue(vm.uiState.value.conflictingVideoIds.isEmpty())
        act { it.skipGroup("review-b") }
        assertTrue(vm.uiState.value.isReviewCompleted)
        assertEquals(setOf("failure"), vm.uiState.value.conflictingVideoIds)
        runBlocking {
            assertEquals(edits, db.downloadedVideoDao().getByAwemeId("failure")!!.tagEditCount)
            assertEquals(setOf("review-a", "review-b"), db.videoTagDao().getTagsForVideo("failure").toSet())
        }
        // 保存失败不应触发新校验或清除已有结果。
        act { it.saveSingleVideoTags("missing-video", listOf("review-a")) }
        assertEquals(setOf("failure"), vm.uiState.value.conflictingVideoIds)
        assertTrue(vm.uiState.value.canValidateTags)
    }

    @Test fun validation_serializesEditsAndRejectsOldSessionAfterQueuedBatchChange() {
        seed(allFailed = true); seedExclusiveRules(); open()
        act { it.saveSingleVideoTags("failure", listOf("review-a", "review-b")) }
        act { it.validateTags() }
        assertEquals(setOf("failure"), vm.uiState.value.conflictingVideoIds)
        val locked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blocker = CoroutineScope(Dispatchers.IO).launch {
            db.withTransaction {
                locked.complete(Unit)
                release.await()
                db.downloadedVideoDao().insert(video("new-video"))
                db.downloadBatchDao().insert(DownloadBatchEntity(createdAtMillis = 2, awemeIds = "new-video"))
            }
        }
        runBlocking { locked.await() }
        try {
            scenario!!.onActivity { vm.validateTags(); vm.validateTags(); vm.saveSingleVideoTags("failure", emptyList()) }
            compose.waitUntil(10_000) { vm.uiState.value.busyAction == "validate" }
            compose.onNodeWithTag("review_validate").assertIsNotEnabled()
        } finally {
            release.complete(Unit)
            runBlocking { blocker.join() }
        }
        compose.waitUntil(10_000) { vm.uiState.value.busyAction == null && vm.uiState.value.analysisItems.isEmpty() }
        assertTrue(vm.uiState.value.conflictingVideoIds.isEmpty())
        assertFalse(vm.uiState.value.canValidateTags)
        runBlocking { assertEquals(setOf("review-a", "review-b"), db.videoTagDao().getTagsForVideo("failure").toSet()) }
    }

    @Test fun validation_readFailureKeepsConflictAndAllowsRetry() {
        seed(allFailed = true); seedExclusiveRules(); open()
        act { it.saveSingleVideoTags("failure", listOf("review-a", "review-b")) }
        act { it.validateTags() }
        assertEquals(setOf("failure"), vm.uiState.value.conflictingVideoIds)
        // 专用测试数据库短暂隐藏标签表，注入真实的读取错误。
        db.openHelper.writableDatabase.execSQL("ALTER TABLE tags RENAME TO validation_hidden_tags")
        try {
            act { it.validateTags() }
            assertEquals(setOf("failure"), vm.uiState.value.conflictingVideoIds)
            assertTrue(vm.uiState.value.canValidateTags)
        } finally {
            db.openHelper.writableDatabase.execSQL("ALTER TABLE validation_hidden_tags RENAME TO tags")
        }
        act { it.saveSingleVideoTags("failure", listOf("review-a")) }
        act { it.validateTags() }
        assertTrue(vm.uiState.value.conflictingVideoIds.isEmpty())
    }

    @Test fun mixedResults_reviewEditRestoreAndOrdering() {
        seed(); open()
        assertEquals(setOf("success", "failure", "empty"), vm.uiState.value.allVideos.map { it.awemeId }.toSet())
        compose.onNodeWithTag("review_all").assertDoesNotExist()
        assertFalse(vm.uiState.value.isReviewCompleted)
        compose.waitUntil(10_000) { vm.uiState.value.groups.size == 2 }
        compose.onNodeWithTag("review_list").performScrollToNode(hasTestTag("review_group_review-a"))
        compose.onNodeWithTag("review_group_review-a").assertExists()
        screenshot("unprocessed")
        compose.onNode(hasText("反选") and hasAnyAncestor(hasTestTag("review_group_review-a"))).performClick()
        compose.waitUntil(10_000) { vm.uiState.value.busyAction == null }
        assertTrue(vm.uiState.value.groups.first { it.tagName == "review-a" }.selectedAwemeIds.isEmpty())
        act { it.invertGroupSelection("review-a") }
        // Two clicks in one main-thread turn must perform only one write.
        act { it.confirmGroup("review-a"); it.confirmGroup("review-a") }
        runBlocking { assertEquals(1, db.downloadedVideoDao().getByAwemeId("success")!!.tagEditCount) }
        assertFalse(vm.uiState.value.isReviewCompleted)
        compose.onNodeWithTag("review_list").performScrollToNode(hasTestTag("review_group_review-b"))
        compose.onNode(hasText("跳过") and hasAnyAncestor(hasTestTag("review_group_review-b"))).performClick()
        compose.waitUntil(10_000) { vm.uiState.value.busyAction == null && vm.uiState.value.isReviewCompleted }
        assertTrue(vm.uiState.value.isReviewCompleted)
        runBlocking {
            assertNull(db.aiTagSuggestionPendingDao().getByAwemeId("success"))
            assertEquals(2, db.videoTagFeedbackDao().countByAwemeId("success"))
        }
        compose.onNodeWithTag("review_list").performScrollToNode(hasTestTag("review_all"))
        compose.onNodeWithTag("review_all").assertIsDisplayed()
        compose.onNodeWithTag("review_list").performScrollToNode(hasTestTag("review_failed"))
        compose.onNodeWithTag("review_failed").assertExists()
        screenshot("completed")
        act { it.saveSingleVideoTags("success", listOf("review-a", "review-b")) }
        runBlocking { assertEquals(2, db.videoTagFeedbackDao().countByAwemeId("success")) }
        act { it.saveSingleVideoTags("failure", listOf("review-b")) }
        assertEquals(3, vm.uiState.value.sessionVideos.size)
        assertEquals(setOf("review-b"), vm.uiState.value.videoExistingTags["failure"])
        act { it.saveSingleVideoTags("failure", listOf("review-b")) }
        runBlocking { assertEquals(1, db.downloadedVideoDao().getByAwemeId("failure")!!.tagEditCount) }
        scenario!!.recreate()
        scenario!!.onActivity { vm = ViewModelProvider(it)[BatchTagReviewViewModel::class.java] }
        compose.waitUntil(10_000) { vm.uiState.value.isReviewCompleted }
        assertEquals(3, vm.uiState.value.sessionVideos.size)
        assertFalse(vm.uiState.value.allVideos.any { it.awemeId == "failure" })
        act { it.undoGroup("review-a") }
        assertFalse(vm.uiState.value.isReviewCompleted)
        compose.onNodeWithTag("review_all").assertDoesNotExist()
    }

    @Test fun compactReasonsQuickTagsAndSingleVideoDeletion() {
        val reason = "画面判断依据需要完整保留。".repeat(14)
        seed(reason = reason)
        val local = kotlin.io.path.createTempDirectory(BlitzApp.instance.cacheDir.toPath(), "review-delete-").toFile()
        val targetFile = File(local, "one.mp4").apply { writeText("目标") }
        val otherFile = File(local, "another.mp4").apply { writeText("保留") }
        val sharedCover = File(local, "shared.jpg").apply { writeText("共同封面") }
        try {
            runBlocking {
                val videos = db.downloadedVideoDao()
                videos.update(videos.getByAwemeId("success")!!.copy(filePath = targetFile.path, coverPath = sharedCover.path))
                videos.update(videos.getByAwemeId("failure")!!.copy(filePath = otherFile.path, coverPath = sharedCover.path))
                db.tagDao().insert(TagEntity("外观分类", id = 903, categoryOnly = true))
                db.tagDao().updateParentTagName("review-a", "外观分类")
                db.tagDao().insert(TagEntity("额外标签", id = 904))
            }
            open()
            compose.onNodeWithText("未打标 (0次)").assertDoesNotExist()
            compose.onNodeWithText("已打标 (≥1次)").assertDoesNotExist()
            compose.onNodeWithText(reason, substring = true).assertDoesNotExist()
            compose.onNodeWithText("查看理由").performClick()
            compose.onNodeWithTag("review_reason_text").assertTextContains(reason, substring = true)
            compose.onNodeWithText(BlitzApp.instance.getString(android.R.string.ok)).performClick()
            act { it.confirmGroup("review-a") }
            act { it.confirmGroup("review-b") }

            fun editResult(id: String) {
                compose.onNodeWithTag("review_list").performScrollToNode(hasTestTag("review_all_$id"))
                compose.onNode(hasText("修改标签") and hasAnyAncestor(hasTestTag("review_all_$id"))).performClick()
            }
            editResult("failure")
            compose.onNodeWithText("外观分类").assertExists()
            compose.onNodeWithTag("review_quick_tag_外观分类").assertDoesNotExist()
            compose.onNodeWithTag("review_quick_tag_额外标签").performClick()
            compose.onNodeWithText("保存").performClick()
            compose.waitUntil(10_000) { vm.uiState.value.videoExistingTags["failure"] == setOf("额外标签") }

            editResult("success")
            compose.onNodeWithTag("review_delete_video").performClick()
            compose.onNodeWithTag("review_delete_cancel").performClick()
            assertTrue(targetFile.isFile)
            compose.onNodeWithTag("review_delete_video").performClick()
            compose.onNodeWithTag("review_delete_confirm").performClick()
            compose.waitUntil(10_000) { vm.uiState.value.busyAction == null &&
                vm.uiState.value.sessionVideos.none { it.awemeId == "success" } }
            assertFalse(targetFile.exists())
            assertTrue(otherFile.isFile)
            assertTrue(sharedCover.isFile)
            runBlocking {
                assertNull(db.downloadedVideoDao().getByAwemeId("success"))
                assertEquals(setOf("empty", "failure"), db.batchAnalysisDao().items("session").map { it.awemeId }.toSet())
            }
            scenario?.close()
            open()
            assertEquals(setOf("empty", "failure"), vm.uiState.value.sessionVideos.map { it.awemeId }.toSet())
        } finally {
            local.deleteRecursively()
        }
    }

    private fun screenshot(name: String) {
        compose.onNodeWithTag("review_list").performScrollToIndex(0)
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        java.io.File(instrumentation.targetContext.filesDir, "batch-review-$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    @Test fun startRechecksEligibilityAndServicePersistsEveryFailureWithoutNetwork() {
        seed(allFailed = true); open()
        runBlocking { db.downloadedVideoDao().incrementTagEditCount(listOf("success")) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        AppSettings.setAiSuggestionEnabled(context, true)
        AppSettings.setGeminiApiKey(context, "test-key-never-sent-missing-local-covers")
        try {
            act { it.startBatchAnalysis() }
            compose.waitUntil(15_000) { vm.uiState.value.analysisItems.size == 2 && vm.uiState.value.isReviewCompleted }
            assertEquals(setOf("failure", "empty"), vm.uiState.value.analysisItems.map { it.awemeId }.toSet())
            assertTrue(vm.uiState.value.analysisItems.all { it.status == "failed" && it.error.isNotBlank() })
            assertFalse(vm.uiState.value.isAnalyzing)
        } finally {
            AppSettings.setAiSuggestionEnabled(context, false)
            AppSettings.setGeminiApiKey(context, "")
        }
    }

    @Test fun interruptedSessionIsRecoverableAndNotReportedAsSuccess() {
        seed(allFailed = true)
        runBlocking {
            db.batchAnalysisDao().saveSession(db.batchAnalysisDao().latestSession()!!.copy(finished = false))
            db.batchAnalysisDao().setResult("session", "failure", "running")
        }
        open()
        assertTrue(vm.uiState.value.isReviewCompleted)
        assertEquals("failed", vm.uiState.value.analysisItems.first { it.awemeId == "failure" }.status)
        assertTrue(vm.uiState.value.analysisItems.first { it.awemeId == "failure" }.error.contains("中断"))
    }

    @Test fun onlyImagesAndEditedVideosLeaveNoCandidates() {
        runBlocking {
            val videos = listOf(video("edited", 2), video("image", media = "image"))
            videos.forEach { db.downloadedVideoDao().insert(it) }
            db.downloadBatchDao().insert(DownloadBatchEntity(createdAtMillis = 1, awemeIds = "edited|image"))
        }
        scenario = ActivityScenario.launch(BatchTagReviewActivity::class.java)
        scenario!!.onActivity { vm = ViewModelProvider(it)[BatchTagReviewViewModel::class.java] }
        compose.waitUntil(10_000) { !vm.uiState.value.isLoading }
        assertTrue(vm.uiState.value.allVideos.isEmpty())
        assertTrue(vm.uiState.value.analysisItems.isEmpty())
        compose.onNodeWithTag("review_all").assertDoesNotExist()
    }

    @Test fun lateSuccessReopensProcessedGroupAndUndoRetainsAllAppliedMembers() {
        seed()
        runBlocking { db.batchAnalysisDao().setResult("session", "empty", "waiting") }
        open()
        act { it.confirmGroup("review-a") }
        runBlocking {
            db.batchAnalysisDao().setResult("session", "empty", "succeeded", analysisId = 101, tags = "review-a")
            db.aiTagSuggestionPendingDao().upsert(AiTagSuggestionPendingEntity("empty", 101, "review-a", 1))
        }
        compose.waitUntil(10_000) { vm.uiState.value.groups.any { it.tagName == "review-a" && !it.isProcessed } }
        assertEquals(listOf("empty"), vm.uiState.value.groups.first { it.tagName == "review-a" }.videos.map { it.awemeId })
        act { it.confirmGroup("review-a") }
        act { it.undoGroup("review-a") }
        runBlocking {
            assertEquals(0, db.downloadedVideoDao().getByAwemeId("success")!!.tagEditCount)
            assertEquals(0, db.downloadedVideoDao().getByAwemeId("empty")!!.tagEditCount)
        }
    }

    @Test fun newBatchClearsOldResultsWithoutLosingFourNewCandidates() {
        seed(allFailed = true); open()
        assertTrue(vm.uiState.value.isReviewCompleted)
        runBlocking {
            val fresh = (1..4).map { video("new-$it") }
            fresh.forEach { db.downloadedVideoDao().insert(it) }
            db.downloadBatchDao().insert(DownloadBatchEntity(createdAtMillis = 2,
                awemeIds = fresh.joinToString("|") { it.awemeId }))
        }
        // The same open page must react to the new download batch.
        compose.waitUntil(10_000) { vm.uiState.value.latestBatchCount == 4 && vm.uiState.value.analysisItems.isEmpty() }
        assertFalse(vm.uiState.value.isReviewCompleted)
        assertTrue(vm.uiState.value.groups.isEmpty())
        assertTrue(vm.uiState.value.sessionVideos.isEmpty())
        assertTrue((1..4).all { n -> vm.uiState.value.allVideos.any { it.awemeId == "new-$n" } })
        compose.onNodeWithTag("review_all").assertDoesNotExist()
        compose.onNodeWithTag("review_failed").assertDoesNotExist()
        // Re-entering must not revive the older session or turn old pending into a new session.
        scenario!!.recreate()
        scenario!!.onActivity { vm = ViewModelProvider(it)[BatchTagReviewViewModel::class.java] }
        compose.waitUntil(10_000) { !vm.uiState.value.isLoading }
        assertEquals(4, vm.uiState.value.latestBatchCount)
        assertTrue(vm.uiState.value.analysisItems.isEmpty())
        runBlocking { assertEquals("session", db.batchAnalysisDao().latestSession()!!.id) }
    }

    @Test fun editingSummaryKeepsItsItemAndScrollPositionWhileSaving() {
        seed(); open()
        act { it.confirmGroup("review-a") }
        act { it.skipGroup("review-b") }
        compose.onNodeWithTag("review_group_review-a").assertDoesNotExist()
        compose.onNodeWithTag("review_group_review-b").assertDoesNotExist()
        compose.onNodeWithTag("review_list").performScrollToIndex(0)
        compose.onNodeWithTag("review_list").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 120f) }
        compose.waitForIdle()
        fun scrollPosition() = compose.onNodeWithTag("review_list").fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange].value()
        val before = scrollPosition()
        assertTrue(before > 0f)
        val locked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blocker = CoroutineScope(Dispatchers.IO).launch {
            db.withTransaction { locked.complete(Unit); release.await() }
        }
        runBlocking { locked.await() }
        try {
            scenario!!.onActivity { vm.saveSingleVideoTags("success", listOf("review-a", "review-b")) }
            compose.waitUntil(10_000) { vm.uiState.value.busyAction == "save" }
            compose.onNodeWithTag("review_all").assertExists()
            assertEquals(before, scrollPosition(), 0.01f)
        } finally {
            release.complete(Unit)
            runBlocking { blocker.join() }
        }
        compose.waitUntil(10_000) { vm.uiState.value.busyAction == null }
        compose.waitForIdle()
        compose.onNodeWithTag("review_all").assertExists()
        compose.onNodeWithTag("review_group_review-a").assertDoesNotExist()
        compose.onNodeWithTag("review_group_review-b").assertDoesNotExist()
        assertEquals(before, scrollPosition(), 0.01f)
    }

    @Test fun diagnosticEntryKeepsGroupSelectionAndOpensZeroSuggestions() {
        check(BlitzApp.instance.packageName == "com.blitz.downloader.recoveryvalidation")
        val app = BlitzApp.instance
        val archive = DiagnosticStorage.archive(app)
        val bytes = byteArrayOf(1, 2, 3)
        val image = Attachment("图0", "images/${bytes.digest()}.jpg", "high", 1, 1)
        fun publish(video: String, tag: String): String {
            val id = newUuid()
            archive.publish(Snapshot(
                id, video, "test", "test", listOf(InputPart(image = image)), mapOf("901" to tag),
                emptyMap(), emptyMap(), null, emptyList(), emptyMap(), emptyMap(), emptyList(),
                emptyMap(), null, emptyList(), "{}", emptyList()
            ), pictures = mapOf(image.path to bytes))
            return id
        }
        seed(analysisUuid = publish("success", "组间共用档案"))
        runBlocking {
            val analyses = db.videoAiAnalysisDao()
            val first = requireNotNull(analyses.getById(100))
            val emptyId = analyses.insert(first.copy(
                id = 0, awemeId = "empty", suggestedTagIds = "", analysisUuid = publish("empty", "零建议档案")
            ))
            db.batchAnalysisDao().saveItems(listOf(BatchAnalysisItemEntity(
                "session", "empty", 2, gson.toJson(video("empty")), "succeeded", analysisId = emptyId
            )))
        }
        open()
        val list = compose.onNodeWithTag("review_list")
        fun scrollPosition() = list.fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange].value()
        fun entry(container: String) = hasText("漏判诊断") and hasAnyAncestor(hasTestTag(container))
        fun openEntry(container: String, title: String) {
            list.performScrollToNode(entry(container))
            val button = compose.onNode(entry(container))
            button.performScrollTo()
            val before = scrollPosition()
            val reviewBefore = vm.uiState.value.groups
            button.assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(15000) {
                compose.onAllNodesWithText(title).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithText("返回").performClick()
            compose.waitUntil(15000) { scenario?.state == Lifecycle.State.RESUMED }
            list.assertExists()
            assertEquals(before, scrollPosition(), 0.01f)
            assertEquals(reviewBefore, vm.uiState.value.groups)
        }
        list.performScrollToNode(hasTestTag("review_group_review-a"))
        compose.onNode(hasText("反选") and hasAnyAncestor(hasTestTag("review_group_review-a")))
            .performScrollTo().performClick()
        compose.waitUntil(10_000) {
            vm.uiState.value.groups.single { it.tagName == "review-a" }.selectedAwemeIds.isEmpty()
        }
        openEntry("review_group_review-a", "组间共用档案")
        openEntry("review_group_review-b", "组间共用档案")
        openEntry("review_zero_suggestions_empty", "零建议档案")
        assertTrue(runBlocking { db.videoTagDao().getTagsForVideo("success") }.isEmpty())
    }

    @Test fun allFailedStillShowsCompleteEditableSummary() {
        seed(allFailed = true); open()
        assertTrue(vm.uiState.value.isReviewCompleted)
        compose.onNodeWithTag("review_all").assertExists()
        act { it.saveSingleVideoTags("failure", listOf("review-a")) }
        assertEquals("failed", vm.uiState.value.analysisItems.first { it.awemeId == "failure" }.status)
        assertEquals(3, vm.uiState.value.sessionVideos.size)
    }

    @Test fun failedDatabaseWriteRollsBackGroupAndAllowsRetry() {
        seed(); open()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_review BEFORE INSERT ON video_tags BEGIN SELECT RAISE(ABORT, 'injected failure'); END")
        try {
            act { it.confirmGroup("review-a") }
            assertFalse(vm.uiState.value.groups.first { it.tagName == "review-a" }.isProcessed)
            runBlocking { assertEquals(0, db.downloadedVideoDao().getByAwemeId("success")!!.tagEditCount) }
        } finally { db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_review") }
        act { it.confirmGroup("review-a") }
        assertTrue(vm.uiState.value.groups.first { it.tagName == "review-a" }.isProcessed)
    }
}
