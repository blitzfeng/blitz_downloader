package com.blitz.downloader.activity

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import androidx.appcompat.widget.Toolbar
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.filters.SdkSuppress
import com.blitz.downloader.R
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.BatchReviewSelection
import com.blitz.downloader.data.SuggestedTagCodec
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.llm.*
import com.blitz.downloader.util.EvidenceFileManager
import com.blitz.downloader.util.VideoFrameExtractor
import com.blitz.downloader.viewmodel.BatchTagReviewViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SelectedVideoAnalysisTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrument.targetContext.applicationContext as RecoveryValidationApp

    @SdkSuppress(minSdkVersion = 29)
    @Test fun distinctFramesAndEvidenceUseSentOrder() = runBlocking {
        val db = app.database
        val id = "frame-dedup-${UUID.randomUUID()}"
        val movie = File.createTempFile("frame-dedup", ".mp4", app.cacheDir)
        val uri = Uri.fromFile(movie)
        val previousKey = AppSettings.getGeminiApiKey(app)
        var evidenceUri: Uri? = null
        var expectedFile: File? = null
        try {
            instrument.context.assets.open("recovery-pattern.mp4").use { source -> movie.outputStream().use(source::copyTo) }
            val extraction = VideoFrameExtractor.extractForAnalysis(app, uri, hasThresholdReferences = false, onStage = null)
            assertTrue(extraction.fallbackAttempts in 0..8)
            assertTrue(extraction.frames.size in 2..8)
            assertTrue(extraction.decodedCount - extraction.duplicateCount >= extraction.frames.size)
            extraction.frames.forEachIndexed { i, image ->
                assertTrue(extraction.frames.take(i).none { it.jpegBytes.contentEquals(image.jpegBytes) })
            }
            assertTrue(extraction.frames.none { it.hasFace })
            val cover = extraction.frames.first()
            val expected = extraction.frames.drop(1)
            val provider = object : LlmProvider {
                override val providerId = "fixture"
                override val modelId = "local"
                override suspend fun generateTagSuggestion(request: TagSuggestionRequest): Result<TagSuggestionResponse> {
                    assertArrayEquals(cover.jpegBytes, request.coverImage.jpegBytes)
                    assertEquals(expected.size, request.keyFrames.size)
                    expected.zip(request.keyFrames).forEach { (before, sent) -> assertArrayEquals(before.jpegBytes, sent.jpegBytes) }
                    return Result.success(TagSuggestionResponse(VisualFeatureProfile(), listOf(
                        TagCandidate(901, .9f, listOf(1), "舞蹈"),
                    )))
                }
                override suspend fun testConnection() = Result.success("本地")
                override suspend fun summarizePreference(request: PreferenceSummaryRequest) = Result.success("")
            }

            db.clearAllTables()
            db.tagDao().insert(TagEntity("舞蹈", id = 901))
            db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = id, userName = "测试", downloadType = "post"))
            app.fixtureAiProvider = provider
            AppSettings.setGeminiApiKey(app, "fixture-local")
            // 用验证包自己创建的媒体记录预留证据图文件，避免测试中切换全部文件权限导致进程退出。
            evidenceUri = checkNotNull(app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "${id}_evidence_1.jpg")
                put(MediaStore.Downloads.MIME_TYPE, "image/jpeg")
                put(MediaStore.Downloads.RELATIVE_PATH, EvidenceFileManager.RELATIVE_EVIDENCE_SUBDIR)
            }))
            checkNotNull(app.contentResolver.openOutputStream(evidenceUri)).close()
            val result = app.aiTagSuggestionRepository.requestSuggestion(id, "", "", cover.jpegBytes, uri).getOrThrow()
            assertEquals(listOf("舞蹈"), result.candidateTagNames)
            val log = AiAnalysisLogStore.getEntries().single { it.awemeId == id }
            assertTrue(log.requestFramesSummary.contains("候选去重 ${extraction.duplicateCount} 张"))
            assertTrue(log.requestFramesSummary.contains("发送前去重 1 张"))
            assertEquals(1 + expected.size, log.personalization!!.currentImageCount)

            val detail = SuggestedTagCodec.decode(db.videoAiAnalysisDao().getById(result.analysisId)!!.suggestedTagIds).getValue(901)
            val path = checkNotNull(detail.evidencePath)
            assertTrue(path.endsWith("_evidence_1.jpg"))
            val expectedPath = EvidenceFileManager.saveDownscaledEvidenceFrame(id, 1, expected.first().jpegBytes, app.cacheDir)
            expectedFile = File(app.cacheDir, checkNotNull(expectedPath))
            val actualBytes = checkNotNull(app.contentResolver.openInputStream(evidenceUri)).use { it.readBytes() }
            assertArrayEquals(expectedFile.readBytes(), actualBytes)
        } finally {
            evidenceUri?.let { app.contentResolver.delete(it, null, null) }
            expectedFile?.delete()
            movie.delete()
            app.fixtureAiProvider = null
            AppSettings.setGeminiApiKey(app, previousKey)
            AiAnalysisLogStore.clearVideo(id)
            db.clearAllTables()
        }
    }

    @Test fun invalidAiReplacementLeavesExistingParentAndOtherSuggestionsAvailable() = runBlocking {
        val db = app.database
        val id = "invalid-ai-replacement"
        val previousKey = AppSettings.getGeminiApiKey(app)
        val provider = object : LlmProvider {
            override val providerId = "fixture"
            override val modelId = "local"
            override suspend fun generateTagSuggestion(request: TagSuggestionRequest): Result<TagSuggestionResponse> {
                assertTrue(request.existingTags.single().isParent)
                assertTrue(TagSuggestionRequestBuilder.buildTagSuggestionPrompt(request).contains("甜妹（直属父标签：颜值）"))
                return Result.success(TagSuggestionResponse(VisualFeatureProfile(), listOf(
                    TagCandidate(13, .77f, listOf(0), "甜妹", "replace", listOf(15), "笑容和神态清楚"),
                    TagCandidate(7, .9f, listOf(0), "舞蹈"),
                )))
            }
            override suspend fun testConnection() = Result.success("本地")
            override suspend fun summarizePreference(request: PreferenceSummaryRequest) = Result.success("")
        }
        val cover = ByteArrayOutputStream().use { out ->
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            try { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out) } finally { bitmap.recycle() }
            out.toByteArray()
        }
        db.clearAllTables()
        try {
            db.tagDao().insert(TagEntity("颜值", id = 15, isExclusive = true))
            db.tagDao().insert(TagEntity("甜妹", id = 13, parentTagName = "颜值"))
            db.tagDao().insert(TagEntity("舞蹈", id = 7))
            db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = id, userName = "测试", downloadType = "post"))
            app.videoTagRepository.addTag(id, "颜值")
            app.fixtureAiProvider = provider
            AppSettings.setGeminiApiKey(app, "fixture-local")

            val result = app.aiTagSuggestionRepository.requestSuggestion(id, "", "", cover, null).getOrThrow()
            assertTrue(result.candidateTagNames.containsAll(listOf("甜妹", "舞蹈")))
            assertTrue(result.tagChanges.isEmpty())
            assertEquals(listOf("颜值"), db.videoTagDao().getTagsForVideo(id))
            assertTrue(db.videoAiAnalysisDao().getById(result.analysisId)!!.succeeded)
            val log = AiAnalysisLogStore.getEntries().single { it.awemeId == id }
            assertEquals(AiAnalysisLogStatus.SUCCESS, log.status)
            assertTrue(AiAnalysisLogFormatter.formatEntryToPlainText(log).contains("「甜妹」已改为普通建议"))
        } finally {
            app.fixtureAiProvider = null
            AppSettings.setGeminiApiKey(app, previousKey)
            AiAnalysisLogStore.clearVideo(id)
            db.clearAllTables()
        }
    }

    @Test fun longPressRestoredVideosAnalyzeSelectedOnlyAndSaveTags() {
        val db = app.database
        val requests = CopyOnWriteArrayList<TagSuggestionRequest>()
        val provider = object : LlmProvider {
            override val providerId = "fixture"
            override val modelId = "local"
            override suspend fun generateTagSuggestion(request: TagSuggestionRequest): Result<TagSuggestionResponse> {
                requests += request
                return Result.success(TagSuggestionResponse(VisualFeatureProfile(), listOf(TagCandidate(901, 0.95f, tagName = "舞蹈"))))
            }
            override suspend fun testConnection() = Result.success("本地")
            override suspend fun summarizePreference(request: PreferenceSummaryRequest) = Result.success("")
        }
        val movie = "Download/bDouyin/videos/已恢复.mp4"
        val sample = File(app.fixture, movie)
        sample.parentFile!!.mkdirs()
        instrument.context.assets.open("recovery-pattern.mp4").use { input -> sample.outputStream().use { input.copyTo(it) } }
        db.clearAllTables()
        val ids = listOf("恢复视频","已编辑视频","排除视频","其他视频")
        runBlocking {
            db.tagDao().insert(TagEntity("舞蹈", id = 901))
            ids.forEachIndexed { i, id ->
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = id, userName = id, desc = id,
                    downloadType = if (i == 0) "recovered" else "post", restoredFromFiles = i == 0,
                    tagEditCount = if (i == 1) 2 else 0, createdAtMillis = 100L - i, filePath = movie))
            }
        }
        com.blitz.downloader.util.MediaPermissions.requiredPermissions().forEach {
            instrument.uiAutomation.grantRuntimePermission(app.packageName, it)
        }
        app.fixtureAiProvider = provider
        AppSettings.setAiSuggestionEnabled(app, true)
        AppSettings.setGeminiApiKey(app, "fixture-local")
        val monitor = instrument.addMonitor(BatchTagReviewActivity::class.java.name, null, false)
        var review: BatchTagReviewActivity? = null
        try {
            ActivityScenario.launch<MainActivity>(MainActivity.intentFor(app, MainActivity.TAB_MANAGE)).use { main ->
                fun menuReady(count: Int): Boolean {
                    var ready = false
                    main.onActivity {
                        val bar = it.findViewById<Toolbar>(R.id.toolbarManage)
                        ready = bar.title.toString().contains(count.toString()) &&
                            bar.menu.findItem(R.id.action_batch_tag_review)?.isVisible == true
                    }
                    return ready
                }
                compose.waitUntil(10000) {
                    var ready = false
                    main.onActivity { ready = it.findViewById<RecyclerView>(R.id.rvManageVideos)
                        ?.findViewHolderForAdapterPosition(2) != null }
                    ready
                }
                main.onActivity { it.findViewById<RecyclerView>(R.id.rvManageVideos).findViewHolderForAdapterPosition(0)!!.itemView.performLongClick() }
                for (position in 1..2) {
                    compose.waitUntil(5000) { menuReady(position) }
                    main.onActivity { it.findViewById<RecyclerView>(R.id.rvManageVideos).findViewHolderForAdapterPosition(position)!!.itemView.performClick() }
                }
                compose.waitUntil(5000) { menuReady(3) }
                main.onActivity {
                    val menu = it.findViewById<Toolbar>(R.id.toolbarManage).menu
                    assertEquals("AI 分析所选视频", menu.findItem(R.id.action_batch_tag_review).title.toString())
                    assertTrue(menu.performIdentifierAction(R.id.action_batch_tag_review, 0))
                }
                val activity = instrument.waitForMonitorWithTimeout(monitor, 10000) as BatchTagReviewActivity
                review = activity
                lateinit var vm: BatchTagReviewViewModel
                instrument.runOnMainSync { vm = ViewModelProvider(activity)[BatchTagReviewViewModel::class.java] }
                compose.waitUntil(10000) { !vm.uiState.value.isLoading && vm.uiState.value.allVideos.size == 3 }
                assertEquals(ids.take(3), vm.uiState.value.allVideos.map { it.awemeId })
                assertTrue(requests.isEmpty())
                instrument.runOnMainSync { vm.toggleVideoExclusion(ids[2]) }
                compose.onNodeWithText("AI 分析").performClick()
                compose.waitUntil(30000) { vm.uiState.value.groups.any { it.tagName == "舞蹈" } &&
                    vm.uiState.value.analysisItems.size == 2 && vm.uiState.value.analysisItems.all { it.isTerminal } }
                assertEquals(ids.take(2), vm.uiState.value.analysisItems.map { it.awemeId })
                assertEquals(2, requests.size)
                assertTrue(requests.all { it.coverImage.jpegBytes.isNotEmpty() && it.keyFrames.isNotEmpty() })
                instrument.runOnMainSync { vm.confirmGroup("舞蹈") }
                compose.waitUntil(15000) { vm.uiState.value.isReviewCompleted && vm.uiState.value.busyAction == null }
                val key = activity.intent.getStringExtra(BatchReviewSelection.EXTRA)!!
                runBlocking {
                    assertTrue(db.downloadBatchDao().getRecentBatches(2).isEmpty())
                    assertEquals(key, db.batchAnalysisDao().latestSession()!!.sourceBatchIds)
                    for ((i, id) in ids.withIndex()) {
                        assertEquals(if (i < 2) listOf("舞蹈") else emptyList<String>(), db.videoTagDao().getTagsForVideo(id))
                    }
                }
                instrument.runOnMainSync { activity.finish() }
                review = null
                val intent = Intent(app, BatchTagReviewActivity::class.java).putExtra(BatchReviewSelection.EXTRA, key)
                ActivityScenario.launch<BatchTagReviewActivity>(intent).use { reopened ->
                    reopened.recreate()
                    reopened.onActivity { vm = ViewModelProvider(it)[BatchTagReviewViewModel::class.java] }
                    compose.waitUntil(10000) { vm.uiState.value.isReviewCompleted }
                    assertEquals(ids.take(2), vm.uiState.value.sessionVideos.map { it.awemeId })
                }
            }
        } finally {
            review?.let { instrument.runOnMainSync { it.finish() } }
            instrument.removeMonitor(monitor)
            AppSettings.setAiSuggestionEnabled(app, false)
            AppSettings.setGeminiApiKey(app, "")
            app.fixtureAiProvider = null
            db.clearAllTables()
        }
    }
}
