package com.blitz.downloader.data

import androidx.room.Room
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.db.*
import com.blitz.downloader.model.groupAiReferenceVideos
import com.blitz.downloader.util.FrameIssue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = DiagnosticLearningApp::class, manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class HistoryImageAuditTest {
    private val app get() = BlitzApp.instance
    private val jpeg get() = File("../tools/diagnostics/sample").walk().first { it.extension == "jpg" }.readBytes()

    private fun feedback(video: String, tag: Long, path: String?, kind: String = "ACCEPTED") =
        VideoTagFeedbackEntity(awemeId = video, analysisId = 1, tagId = tag, kind = kind,
            confidence = null, createdAtMillis = tag, evidenceImagePath = path)

    @Test fun scopedRemovalLeavesEvidenceFeedbackAndOtherImagesIntact() = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try {
            val root = File(app.cacheDir, newUuid()).apply { mkdirs() }
            val a = File(root, "a.jpg").apply { writeBytes(jpeg) }
            File(root, "b.jpg").writeBytes(jpeg)
            db.tagDao().insert(TagEntity("蓝色", id = 1))
            db.tagDao().insert(TagEntity("服装", id = 2))
            db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = "first", userName = "作者",
                downloadType = "post", videoAuthorSecUserId = "author"))
            db.videoTagDao().insert(VideoTagEntity("first", "蓝色"))
            db.videoTagFeedbackDao().insertAll(listOf(
                feedback("first", 1, "a.jpg"), feedback("first", 2, "a.jpg", "REJECTED"),
                feedback("first", 3, "b.jpg"), feedback("first", 4, null, "MISSED"),
                feedback("other", 1, "a.jpg"),
            ))
            val audit = HistoryImageAudit(app, db, root)
            val before = db.aiReferenceDao().observeReferenceRows().first()
            val rows = audit.check(setOf("first")) { _, _ -> }
            assertEquals(2, rows.size)
            val target = rows.single { it.image.path == "a.jpg" }
            assertEquals(setOf("蓝色", "服装"), target.feedback.map { it.tagName }.toSet())
            assertFalse(target.sceneAvailable)
            assertTrue(target.removable)
            assertArrayEquals(jpeg, audit.preview(target))
            assertArrayEquals(jpeg, audit.loadForSuggestion("first", "a.jpg")!!.jpegBytes)
            assertEquals(before, audit.visibleRows().first())
            assertEquals(1, audit.remove(listOf(target, target)))
            assertEquals(0, audit.remove(listOf(target)))
            val reopened = HistoryImageAudit(app, db, root)
            assertNull(reopened.loadForSuggestion("first", "a.jpg"))
            assertArrayEquals(jpeg, reopened.loadForSuggestion("first", "b.jpg")!!.jpegBytes)
            assertArrayEquals(jpeg, reopened.loadForSuggestion("other", "a.jpg")!!.jpegBytes)
            val first = groupAiReferenceVideos(reopened.visibleRows().first()).single { it.awemeId == "first" }
            assertEquals(listOf("b.jpg"), first.evidencePaths)
            assertEquals(4, first.feedbackCount)
            assertFalse(first.excluded)
            assertTrue("蓝色" in first.acceptedTags && "服装" in first.rejectedTags)
            assertEquals(before, db.aiReferenceDao().observeReferenceRows().first())
            assertEquals(listOf("蓝色"), db.videoTagDao().getTagsForVideo("first"))
            assertArrayEquals(jpeg, a.readBytes())
            a.writeBytes(jpeg + byteArrayOf(7))
            assertNotNull(reopened.loadForSuggestion("first", "a.jpg"))
            assertTrue(reopened.visibleRows().first().any { it.awemeId == "first" && it.evidenceImagePath == "a.jpg" })
        } finally { db.close() }
    }

    @Test fun missingImagesAndChangedFeedbackAreNeverRemoved() = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try {
            val root = File(app.cacheDir, newUuid()).apply { mkdirs() }
            val file = File(root, "e.jpg").apply { writeBytes(jpeg) }
            val audit = HistoryImageAudit(app, db, root)
            val feedback = db.videoTagFeedbackDao()
            feedback.insertAll(listOf(feedback("video", 1, "e.jpg"), feedback("video", 2, "missing.jpg")))
            val rows = audit.check(setOf("video")) { _, _ -> }
            val missing = rows.single { FrameIssue.MISSING in it.issues }
            assertFalse(missing.removable)
            assertTrue(runCatching { audit.remove(listOf(missing)) }.isFailure)
            val valid = rows.single { it.removable }
            file.writeBytes(jpeg + byteArrayOf(1))
            assertNull(audit.preview(valid))
            assertEquals(0, audit.remove(listOf(valid)))
            file.writeBytes(jpeg)
            db.aiReferenceDao().setExcluded(listOf("video"), true, 5)
            assertEquals(0, audit.remove(listOf(valid)))
            val excluded = audit.check(setOf("video")) { _, _ -> }.single { it.removable }
            feedback.insertAll(listOf(feedback("video", 3, "e.jpg", "REJECTED")))
            assertEquals(0, audit.remove(listOf(excluded)))
            assertArrayEquals(jpeg, audit.loadForSuggestion("video", "e.jpg")!!.jpegBytes)
            assertEquals(listOf("video"), db.aiReferenceDao().excludedVideoIds())
        } finally { db.close() }
    }
}
