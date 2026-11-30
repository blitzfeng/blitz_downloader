package com.blitz.downloader.activity

import android.content.Intent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.data.BatchReviewSelection
import com.blitz.downloader.data.db.AiTagSuggestionPendingEntity
import com.blitz.downloader.data.db.BatchAnalysisItemEntity
import com.blitz.downloader.data.db.BatchAnalysisSessionEntity
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.data.db.VideoAiAnalysisEntity
import com.blitz.downloader.viewmodel.BatchTagReviewViewModel
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CategoryOnlyBatchReviewTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun existingSessionCanConfirmUndoAndReopenWithoutParent() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(app is RecoveryValidationApp && app.packageName == "com.blitz.downloader.recoveryvalidation")
        val db = app.database
        val ids = listOf("category-suggestion", "category-only-suggestion")
        val key = BatchReviewSelection.save(app, ids)
        val intent = Intent(app, BatchTagReviewActivity::class.java).putExtra(BatchReviewSelection.EXTRA, key)
        db.clearAllTables()
        try {
            runBlocking {
                db.tagDao().insertAll(listOf(
                    TagEntity("风格", id = 23, isExclusive = true),
                    TagEntity("性感", id = 26, parentTagName = "风格"),
                    TagEntity("颜值", id = 15),
                ))
                val now = System.currentTimeMillis()
                val session = BatchAnalysisSessionEntity("category-review", now, key, finished = true,
                    reviewJson = """{"processed":["颜值"],"applied":{},"automatic":[],"undone":[],"selections":{},"knownIds":["category-suggestion","category-only-suggestion"],"removed":{}}""")
                db.batchAnalysisDao().saveSession(session)
                val items = ids.mapIndexed { position, id ->
                    val video = DownloadedVideoEntity(awemeId = id, downloadType = "post", userName = "测试")
                    db.downloadedVideoDao().insert(video)
                    val names = if (position == 0) "颜值|性感|风格" else "风格"
                    val suggestions = if (position == 0) "15:0.9|26:0.8|23:0.8" else "23:0.9"
                    val analysisId = db.videoAiAnalysisDao().insert(VideoAiAnalysisEntity(
                        awemeId = id, provider = "fixture", model = "local", profileVersion = 1,
                        suggestedTagIds = suggestions, succeeded = true, createdAtMillis = now,
                    ))
                    db.aiTagSuggestionPendingDao().upsert(AiTagSuggestionPendingEntity(id, analysisId, names, now))
                    BatchAnalysisItemEntity(session.id, id, position, Gson().toJson(video),
                        BatchAnalysisItemEntity.SUCCEEDED, analysisId = analysisId, suggestedTags = names)
                }
                db.batchAnalysisDao().saveItems(items)
                assertNull(app.videoTagRepository.saveTagConfiguration("风格", "", true, true, true))
            }
            lateinit var vm: BatchTagReviewViewModel
            ActivityScenario.launch<BatchTagReviewActivity>(intent).use { scenario ->
                scenario.onActivity { vm = ViewModelProvider(it)[BatchTagReviewViewModel::class.java] }
                compose.waitUntil(10000) { vm.uiState.value.groups.size == 2 }
                assertEquals(setOf("性感", "颜值"), vm.uiState.value.groups.map { it.tagName }.toSet())
                assertTrue(vm.uiState.value.groups.single { it.tagName == "颜值" }.isProcessed)
                assertEquals(ids, vm.uiState.value.sessionVideos.map { it.awemeId })
                assertTrue(vm.uiState.value.videoSuggestedTags.getValue(ids[1]).isEmpty())
                scenario.onActivity { vm.confirmGroup("性感") }
                compose.waitUntil(10000) { vm.uiState.value.busyAction == null && vm.uiState.value.isReviewCompleted }
                runBlocking {
                    assertEquals(listOf("性感"), db.videoTagDao().getTagsForVideo(ids[0]))
                    assertFalse(db.videoTagFeedbackDao().getRecentGlobal(10).any { it.tagId == 23L })
                }
                scenario.onActivity { vm.undoGroup("性感") }
                compose.waitUntil(10000) { vm.uiState.value.busyAction == null && !vm.uiState.value.isReviewCompleted }
                runBlocking { assertTrue(db.videoTagDao().getTagsForVideo(ids[0]).isEmpty()) }
            }
            ActivityScenario.launch<BatchTagReviewActivity>(intent).use { scenario ->
                scenario.onActivity { vm = ViewModelProvider(it)[BatchTagReviewViewModel::class.java] }
                compose.waitUntil(10000) { vm.uiState.value.groups.size == 2 }
                assertFalse(vm.uiState.value.groups.any { it.tagName == "风格" })
                scenario.onActivity { vm.saveSingleVideoTags(ids[1], listOf("性感")) }
                compose.waitUntil(10000) { vm.uiState.value.videoExistingTags[ids[1]] == setOf("性感") }
                runBlocking { assertEquals(0, db.videoTagDao().countByTag("风格")) }
            }
        } finally {
            db.clearAllTables()
        }
    }
}
