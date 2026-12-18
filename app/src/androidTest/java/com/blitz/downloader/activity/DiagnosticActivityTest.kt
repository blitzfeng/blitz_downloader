package com.blitz.downloader.activity

import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Environment
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.*
import com.blitz.downloader.data.db.BatchAnalysisItemEntity
import com.blitz.downloader.data.db.BatchAnalysisSessionEntity
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.data.db.VideoAiAnalysisEntity
import com.blitz.downloader.dialog.DiagnosticNotice
import com.blitz.downloader.llm.*
import com.blitz.downloader.service.AiBatchAnalysisService
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** 只允许独立验证包，绝不使用正式下载目录或线上服务。 */
class DiagnosticActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun jpeg(color: Int) = ByteArrayOutputStream().use { out ->
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out))
            out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun offlineProvider(beforeReply: suspend () -> Unit = {}): LlmProvider = object : LlmProvider {
        override val providerId = "fixture"
        override val modelId = "local"
        override suspend fun generateTagSuggestion(request: TagSuggestionRequest): Result<TagSuggestionResponse> {
            beforeReply()
            request.capture?.invoke(listOf(WirePart(text = request.desc),
                WirePart(bytes = request.coverImage.jpegBytes, detail = "high")), "{}")
            return Result.success(TagSuggestionResponse(VisualFeatureProfile(), emptyList()))
        }
        override suspend fun testConnection() = Result.success("本地")
        override suspend fun summarizePreference(request: PreferenceSummaryRequest) = Result.success("")
    }

    @SdkSuppress(minSdkVersion = 30)
    @Test fun publicArchiveIsPublishedOnlyAfterNotice() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName == "com.blitz.downloader.recoveryvalidation")
        assumeTrue("需要在固定隔离模拟器给独立包授予所有文件访问", Environment.isExternalStorageManager())
        // 只有此用例使用隔离模拟器的公共下载目录，其余用例继续使用独立包缓存。
        val context = object : ContextWrapper(app) {
            override fun getPackageName() = "com.blitz.downloader"
        }
        val prefs = AppSettings.diagnostics(app)
        val hadNotice = prefs.getBoolean("notice", false)
        val archive = DiagnosticStorage.archive(context)
        val id = newUuid()
        val video = "public-$id"
        val bytes = jpeg(Color.YELLOW)
        val request = TagSuggestionRequest(ImagePart(bytes, false), emptyList(), "公共目录合成样本",
            listOf(TagWordEntry(1, "黄色")))
        try {
            prefs.edit().putBoolean("notice", false).commit()
            val failure = runCatching {
                DiagnosticStorage.capture(context, id, video, "fixture", "local", request, null,
                    listOf(WirePart(text = request.desc), WirePart(bytes = bytes, detail = "high")), "{}",
                    TagSuggestionResponse(VisualFeatureProfile(), emptyList()), emptyList(), emptyList(), listOf("local"))
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            val directory = DiagnosticStorage.root(context).resolve(id)
            assertFalse(directory.exists())
            ActivityScenario.launch<DiagnosticActivity>(Intent(app, DiagnosticActivity::class.java)).use { screen ->
                screen.onActivity { DiagnosticNotice().show(it.supportFragmentManager, "diagnosticNotice") }
                compose.onNodeWithText("AI 漏判诊断资料").assertIsDisplayed()
                assertTrue(compose.onAllNodesWithText(DiagnosticStorage.notice).fetchSemanticsNodes().isNotEmpty())
                compose.onNodeWithText("知道了").performClick()
                assertTrue(prefs.getBoolean("notice", false))
            }
            DiagnosticStorage.retry(context, id, video)
            assertTrue(directory.resolve("manifest-1.json").isFile)
            assertTrue(id in DiagnosticStorage.archive(context).ids())
            val dossier = archive.open(id, video)
            assertTrue(dossier.usable)
            assertArrayEquals(bytes, archive.image(id, dossier.snapshot.pictures.single()))
        } finally {
            prefs.edit().putBoolean("notice", hadNotice).commit()
        }
    }

    @Test fun zeroCandidatesOfflineCheckAndHistory() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName == "com.blitz.downloader.recoveryvalidation")
        val id = newUuid()
        val video = "offline-$id"
        val archive = DiagnosticStorage.archive(app)
        check(DiagnosticStorage.root(app).canonicalFile.parentFile == app.cacheDir.canonicalFile)
        val bytes = jpeg(Color.BLUE)
        val image = DiagnosticStorage.picture("图0", bytes, "high", null)
        val snapshot = Snapshot(id,video,"openai","gpt-test",listOf(InputPart("仅合成样例"),InputPart(image=image)),
            mapOf("199999" to "合成蓝色"),emptyMap(),mapOf("R1" to "合成规则\n".repeat(10)),1,emptyList(),emptyMap(),
            emptyMap(),emptyList(),emptyMap(),null,emptyList(),"{}",emptyList())
        archive.publish(snapshot,pictures = mapOf(image.path to bytes))
        val dao = app.database.videoAiAnalysisDao()
        val row = VideoAiAnalysisEntity(awemeId=video,provider="openai",model="gpt-test",profileVersion=1,
            succeeded=true,createdAtMillis=System.currentTimeMillis(),analysisUuid=id)
        val analysis = runBlocking { dao.insert(row) }
        fun open(value: Long) = ActivityScenario.launch<DiagnosticActivity>(
            Intent(app,DiagnosticActivity::class.java).putExtra("analysis",value))
        fun waitFor(text: String) {
            compose.waitUntil(15000) { compose.onAllNodesWithText(text,substring=true).fetchSemanticsNodes().isNotEmpty() }
        }
        open(analysis).use {
            waitFor("合成蓝色")
            compose.onNodeWithText("显示全部规则").performScrollTo().performClick()
            compose.onNodeWithText("收起规则").performScrollTo().performClick()
            compose.onNodeWithText("图0").performScrollTo().performClick()
            compose.waitUntil(15000) {
                compose.onAllNodesWithContentDescription("图0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("合成蓝色").performScrollTo().performClick()
            waitFor("模型未返回候选")
            compose.onNodeWithText("保留本次离线检查").performScrollTo().performClick()
            compose.waitUntil(15000) { archive.open(id,video).events.size == 1 }
        }
        ActivityScenario.launch<DiagnosticActivity>(Intent(app, DiagnosticActivity::class.java)).use {
            waitFor("#$analysis · $video")
            compose.onNodeWithText("#$analysis · $video", substring = true).performScrollTo().performClick()
            waitFor("本地检查")
            compose.onNodeWithText("返回").performClick()
        }
        assertEquals("离线检查",archive.open(id,video).events.single().state)
        val legacy = runBlocking { dao.insert(row.copy(analysisUuid=null)) }
        open(legacy).use { waitFor("原图不可用") }
        val missing = File(DiagnosticStorage.root(app), "$id/${image.path}")
        assertTrue(missing.delete())
        open(analysis).use {
            waitFor("缺失或摘要不符")
            waitFor("将以当前配置生成新记录")
            compose.onNodeWithText("预览独立复查 · 一次多标签").assertDoesNotExist()
        }
        val prefs = AppSettings.diagnostics(app)
        val hadNotice = prefs.getBoolean("notice", false)
        val previousKey = AppSettings.getGeminiApiKey(app)
        val previousProvider = app.fixtureAiProvider
        val replacement = jpeg(Color.GREEN)
        try {
            prefs.edit().putBoolean("notice", true).commit()
            AppSettings.setGeminiApiKey(app, "fixture-local")
            app.fixtureAiProvider = offlineProvider()
            val rebuilt = runBlocking {
                app.database.tagDao().insert(TagEntity("合成重建标签", id = 199999))
                app.aiTagSuggestionRepository.requestSuggestion(video, "", "重新分析合成样例", replacement, null).getOrThrow()
            }
            val newId = requireNotNull(runBlocking { dao.getById(rebuilt.analysisId) }?.analysisUuid)
            assertNotEquals(id, newId)
            val fresh = archive.open(newId, video)
            assertArrayEquals(replacement, archive.image(newId, fresh.snapshot.pictures.single()))
            assertFalse(archive.open(id, video).usable)
        } finally {
            app.fixtureAiProvider = previousProvider
            AppSettings.setGeminiApiKey(app, previousKey)
            prefs.edit().putBoolean("notice", hadNotice).commit()
        }
        assertEquals(0,runBlocking { app.database.videoTagFeedbackDao().countByAwemeId(video) })
        assertTrue(runBlocking { app.database.videoTagDao().getTagsForVideo(video) }.isEmpty())
        assertEquals(id,runBlocking { dao.getById(analysis) }?.analysisUuid)
    }

    @Test fun excludedSourceAllowsPreviewAndBlocksConfirmation() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName == "com.blitz.downloader.recoveryvalidation")
        val db = app.database
        val archive = DiagnosticStorage.archive(app)
        val id = newUuid()
        val current = "preview-$id"
        val removed = "excluded-$id"
        val photo = jpeg(Color.BLUE)
        val picture = DiagnosticStorage.picture("图0", photo, "high", null)
        val tag = "隔离预览标签"
        val snapshot = Snapshot(id, current, "openai", "fixture", listOf(InputPart("合成"),InputPart(image = picture)),
            mapOf("199994" to tag),emptyMap(),emptyMap(),null,listOf(removed),emptyMap(),emptyMap(),
            emptyList(),emptyMap(),null,emptyList(),"{}",emptyList())
        archive.publish(snapshot, pictures = mapOf(picture.path to photo))
        val analysis = runBlocking {
            db.tagDao().insert(TagEntity(tag, id = 199994))
            db.aiReferenceDao().setExcluded(listOf(removed),true,1)
            db.videoAiAnalysisDao().insert(VideoAiAnalysisEntity(awemeId = current, provider = "openai",
                model = "fixture", profileVersion = 1, succeeded = true,
                createdAtMillis = System.currentTimeMillis(), analysisUuid = id))
        }
        try {
            ActivityScenario.launch<DiagnosticActivity>(
                Intent(app, DiagnosticActivity::class.java).putExtra("analysis", analysis)
            ).use {
                compose.waitUntil(15000) { compose.onAllNodesWithText(tag).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("本地检查 · 离线").assertHasNoClickAction()
                compose.onNodeWithText("查看当次参考作品 · $removed").assertHasClickAction()
                compose.onNodeWithText(tag).performScrollTo().performClick()
                compose.onNodeWithText("预览独立复查 · 一次多标签").performScrollTo().performClick()
                val confirm = "确认发送一次 · 可能收费"
                compose.waitUntil(15000) { compose.onAllNodesWithText(confirm).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(confirm).assertIsNotEnabled()
                compose.onNodeWithText("返回编辑").performScrollTo().performClick()
                compose.onNodeWithText(tag).assertIsSelected()
                assertTrue(archive.open(id,current).events.isEmpty())
            }
        } finally {
            runBlocking { db.aiReferenceDao().setExcluded(listOf(removed),false,2) }
        }
    }

    @Test fun manualKeyFrameOnlyAffectsNewAnalysisAfterConfirmation() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName == "com.blitz.downloader.recoveryvalidation")
        val id = newUuid()
        val video = "pick-$id"
        val store = com.blitz.downloader.util.FramePickStore(app, video)
        val file = File.createTempFile("frame-pick", ".mp4", app.cacheDir)
        val uri = android.net.Uri.fromFile(file)
        val archive = DiagnosticStorage.archive(app)
        val input = jpeg(Color.RED)
        val original = DiagnosticStorage.picture("图1", input, "high", 100L)
        val snapshot = Snapshot(id, video, "openai", "fixture", listOf(InputPart(image = original)),
            emptyMap(), emptyMap(), emptyMap(), null, emptyList(), emptyMap(), emptyMap(), emptyList(),
            emptyMap(), null, emptyList(), "{}", emptyList())
        archive.publish(snapshot, pictures = mapOf(original.path to input))
        try {
            instrument.context.assets.open("video-tap.mp4").use { source -> file.outputStream().use(source::copyTo) }
            val analysis = runBlocking {
                app.database.downloadedVideoDao().insert(DownloadedVideoEntity(
                    awemeId = video, userName = "测试", downloadType = "post", filePath = file.path))
                app.database.videoAiAnalysisDao().insert(VideoAiAnalysisEntity(
                    awemeId = video, provider = "openai", model = "fixture", profileVersion = 1,
                    succeeded = true, createdAtMillis = System.currentTimeMillis(), analysisUuid = id))
            }
            fun click(text: String) {
                compose.waitUntil(15000) {
                    compose.onAllNodes(hasText(text) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(text).performScrollTo().performClick()
            }
            ActivityScenario.launch<DiagnosticActivity>(
                Intent(app, DiagnosticActivity::class.java).putExtra("analysis", analysis)
            ).use {
                click("图1")
                for (save in listOf(false, true)) {
                    click("从原视频替换图1")
                    click("进 0.1 秒")
                    click("使用这张图")
                    compose.waitUntil(15000) {
                        compose.onAllNodesWithText("使用这张图").fetchSemanticsNodes().isEmpty()
                    }
                    click(if (save) "保存给新分析" else "取消")
                    compose.waitUntil(15000) {
                        compose.onAllNodesWithText("保存给新分析").fetchSemanticsNodes().isEmpty()
                    }
                    assertEquals(if (save) listOf(200L) else emptyList<Long>(), store.load(uri).map { it.ms })
                }
                val frames = com.blitz.downloader.util.VideoFrameExtractor.extractForAnalysis(
                    app, uri, false, null, store.load(uri)).frames
                assertEquals(200L, frames.single().estimatedMs)
                assertTrue(archive.open(id, video).events.isEmpty())
                assertArrayEquals(input, archive.image(id, original))
                click("重新选帧 / 手动替换")
                click("恢复自动选帧")
                compose.waitUntil(15000) { store.load(uri).isEmpty() }
            }
        } finally {
            store.reset()
            file.delete()
        }
    }

    @Test fun correctionKeepsOriginalInputAndLeavingDoesNotApplyTags() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName == "com.blitz.downloader.recoveryvalidation")
        val id = newUuid()
        val video = "correction-$id"
        val database = app.database
        val archive = DiagnosticStorage.archive(app)
        val input = jpeg(Color.RED)
        val original = DiagnosticStorage.picture("图0", input, "high", null)
        val snapshot = Snapshot(
            id, video, "openai", "gpt-test", listOf(InputPart(image = original)),
            mapOf("199998" to "合成红色"), emptyMap(), emptyMap(), null, emptyList(), emptyMap(),
            emptyMap(), emptyList(), emptyMap(), null, emptyList(), "{}", emptyList()
        )
        archive.publish(snapshot, pictures = mapOf(original.path to input))
        val localVideo = File.createTempFile("diagnostic-", ".mp4", app.cacheDir)
        try {
            instrument.context.assets.open("video-tap.mp4").use { source ->
                localVideo.outputStream().use(source::copyTo)
            }
            val analysis = runBlocking {
                database.downloadedVideoDao().insert(DownloadedVideoEntity(
                    awemeId = video, userName = "测试", downloadType = "post", filePath = localVideo.path
                ))
                database.videoAiAnalysisDao().insert(VideoAiAnalysisEntity(
                    awemeId = video, provider = "openai", model = "gpt-test", profileVersion = 1,
                    succeeded = true, createdAtMillis = System.currentTimeMillis(), analysisUuid = id
                ))
            }
            val intent = Intent(app, DiagnosticActivity::class.java).putExtra("analysis", analysis)
            fun fillCorrection() {
                compose.waitUntil(15000) {
                    compose.onAllNodesWithText("合成红色").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("合成红色").performScrollTo().performClick()
                compose.onNodeWithText("图0").performScrollTo().performClick()
                compose.onNodeWithText("选入追问或人工证据").performScrollTo().performClick()
                compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("从原视频选取补图"))
                compose.onNodeWithText("从原视频选取补图").performScrollTo().performClick()
                compose.waitUntil(15000) {
                    compose.onAllNodes(hasText("选用这张补图") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("进 0.1 秒").performScrollTo().performClick()
                compose.waitUntil(15000) {
                    compose.onAllNodes(hasText("选用这张补图") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("选用这张补图").performScrollTo().performClick()
                compose.waitUntil(15000) {
                    compose.onAllNodesWithText("加入此次纠正").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("加入此次纠正").performScrollTo().assertIsOn()
                compose.onNodeWithText("我的判定理由").performScrollTo().performTextInput("合成样例中有对应画面")
            }
            ActivityScenario.launch<DiagnosticActivity>(intent).use {
                fillCorrection()
                compose.onNodeWithText("返回").performClick()
            }
            assertTrue(archive.open(id, video).events.isEmpty())
            ActivityScenario.launch<DiagnosticActivity>(intent).use {
                fillCorrection()
                compose.onNodeWithText("确认漏判 · 合成红色").performScrollTo().performClick()
                compose.waitUntil(15000) { archive.open(id, video).events.size == 1 }
            }
            val saved = archive.open(id, video)
            assertEquals(snapshot, saved.snapshot)
            assertArrayEquals(input, archive.image(id, original))
            val correction = saved.events.single()
            assertEquals(listOf("199998"), correction.targets)
            assertEquals("合成样例中有对应画面", correction.question)
            assertEquals(original, correction.pictures.first())
            val supplement = correction.pictures.last()
            assertEquals("原视频补图 · 首次未发送 · 100ms", supplement.label)
            assertEquals(100L, supplement.estimatedMs)
            assertTrue(archive.image(id, supplement).isNotEmpty())
            assertTrue(runBlocking { database.videoTagDao().getTagsForVideo(video) }.isEmpty())
            assertEquals(0, runBlocking { database.videoTagFeedbackDao().countByAwemeId(video) })
        } finally {
            localVideo.delete()
        }
    }

    @Test fun batchFinishesAfterLeavingAndKeepsAllOfflineArchives() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName == "com.blitz.downloader.recoveryvalidation")
        val database = app.database
        val sessions = database.batchAnalysisDao()
        val session = newUuid()
        val prefs = AppSettings.diagnostics(app)
        val hadNotice = prefs.getBoolean("notice", false)
        val hadAi = AppSettings.isAiSuggestionEnabled(app)
        val previousKey = AppSettings.getGeminiApiKey(app)
        val cover = File.createTempFile("diagnostic-batch-", ".jpg", app.cacheDir).apply { writeBytes(jpeg(Color.GREEN)) }
        val videos = (1..100).map { number ->
            DownloadedVideoEntity(awemeId = "batch-$session-$number", userName = "合成批次", desc = "样例 $number",
                downloadType = "post", coverPath = cover.path)
        }
        val hits = AtomicInteger()
        val allowReply = CompletableDeferred<Unit>()
        val previousProvider = app.fixtureAiProvider
        app.fixtureAiProvider = offlineProvider {
            hits.incrementAndGet()
            allowReply.await()
        }
        AppSettings.setAiSuggestionEnabled(app, true)
        AppSettings.setGeminiApiKey(app, "fixture-local")
        prefs.edit().putBoolean("notice", true).commit()
        val intent = Intent(app, DiagnosticActivity::class.java)
        try {
            ActivityScenario.launch<DiagnosticActivity>(intent).use {
                val started = runBlocking {
                    AiBatchAnalysisService.start(app, videos.map { it.awemeId }, session) {
                        val gson = Gson()
                        database.tagDao().insert(TagEntity("合成批次标签", id = 199997))
                        videos.forEach { database.downloadedVideoDao().insert(it) }
                        sessions.saveSession(BatchAnalysisSessionEntity(session, System.currentTimeMillis(), "diagnostic-fixture"))
                        sessions.saveItems(videos.mapIndexed { index, video ->
                            BatchAnalysisItemEntity(session, video.awemeId, index, gson.toJson(video))
                        })
                    }
                }
                assertTrue(started)
                compose.waitUntil(30000) { hits.get() > 0 }
                assertTrue(AiBatchAnalysisService.isSessionActive(session))
            }
            allowReply.complete(Unit)
            compose.waitUntil(180000) { !AiBatchAnalysisService.isSessionActive(session) }
            assertEquals(videos.size, hits.get())
            assertEquals(true, runBlocking { sessions.latestSession()?.takeIf { it.id == session }?.finished })
            val archive = DiagnosticStorage.archive(app)
            val results = runBlocking {
                sessions.items(session).map { item ->
                    assertEquals(BatchAnalysisItemEntity.SUCCEEDED, item.status)
                    assertEquals("", item.suggestedTags)
                    requireNotNull(database.videoAiAnalysisDao().getById(requireNotNull(item.analysisId)))
                }
            }
            assertEquals(videos.size, results.map { it.analysisUuid }.toSet().size)
            for (result in results) {
                val dossier = archive.open(requireNotNull(result.analysisUuid), result.awemeId)
                assertTrue(dossier.usable)
                assertEquals(listOf("图0"), dossier.snapshot.pictures.map { it.label })
            }
        } finally {
            allowReply.complete(Unit)
            if (AiBatchAnalysisService.isSessionActive(session)) app.stopService(Intent(app, AiBatchAnalysisService::class.java))
            app.fixtureAiProvider = previousProvider
            AppSettings.setAiSuggestionEnabled(app, hadAi)
            AppSettings.setGeminiApiKey(app, previousKey)
            prefs.edit().putBoolean("notice", hadNotice).commit()
            cover.delete()
        }
    }

    @Test fun opensSavedBatchAfterOfflineRestart() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("diagnosticRestart") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName == "com.blitz.downloader.recoveryvalidation")
        val db = app.database
        val first = runBlocking {
            val session = requireNotNull(db.batchAnalysisDao().latestSession())
            assertEquals("diagnostic-fixture", session.sourceBatchIds)
            assertTrue(session.finished)
            val items = db.batchAnalysisDao().items(session.id)
            assertEquals(100, items.size)
            requireNotNull(db.videoAiAnalysisDao().getById(requireNotNull(items.first().analysisId)))
        }
        ActivityScenario.launch<DiagnosticActivity>(
            Intent(app, DiagnosticActivity::class.java).putExtra("analysis", first.id)
        ).use {
            compose.waitUntil(15000) {
                compose.onAllNodesWithText("本地检查 · 离线").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("图0").performScrollTo().performClick()
            compose.waitUntil(15000) {
                compose.onAllNodesWithContentDescription("图0").fetchSemanticsNodes().isNotEmpty()
            }
        }
    }
}
