package com.blitz.downloader.data

import androidx.room.Room
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.util.FrameIssue
import kotlinx.coroutines.Dispatchers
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
class ThresholdFrameAuditTest {
    private val app get() = BlitzApp.instance
    private val jpeg get() = File("../tools/diagnostics/sample").walk().first { it.extension == "jpg" }.readBytes()

    @Test fun deletionIsScopedAndStaleSelectionDoesNotRemoveAnything() {
        val file = File.createTempFile("check-", ".mp4", app.cacheDir)
        val choice = ThresholdFrameChoice(app, 1, "upper", file)
        val auto = choice.selection
        val image = ImagePart(jpeg, false, 500)
        val cache = choice.cache(app.cacheDir, auto)
        cache.write(image)
        choice.select(800)
        assertFalse(choice.remove(app.cacheDir, auto, listOf(image)))
        assertNotNull(cache.read())
        assertEquals(800L, choice.time)
        choice.select(null)
        assertTrue(choice.remove(app.cacheDir, auto, listOf(image)))
        assertNull(cache.read())
        val current = ThresholdFrameChoice(app, 1, "upper", file).selection
        assertFalse(current.accepts(ImagePart(jpeg, false, 900)))
        assertFalse(current.accepts(ImagePart(byteArrayOf(1), false, 500)))
        assertTrue(current.accepts(ImagePart(byteArrayOf(1), false, 900)))
        assertTrue(ThresholdFrameChoice(app, 2, "upper", file).selection.accepts(image))
        assertTrue(ThresholdFrameChoice(app, 1, "lower", file).selection.accepts(image))
        file.writeText("replacement")
        assertTrue(ThresholdFrameChoice(app, 1, "upper", file).selection.accepts(image))
    }

    @Test fun checkIsReadOnlyAndRemovalPreservesOtherEvidence() = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try {
            val dao = db.tagThresholdDao()
            db.tagDao().insert(TagEntity("蓝", id = 1))
            val pair = TagThresholdExamples(1, "upper", "蓝色完整", "lower", "色调较弱")
            dao.saveExamples(pair)
            val extra = TagThresholdLearningExample(1, "extra", TagThresholdLearningExample.UPPER_EXTRA, true, "补充")
            val excellent = extra.copy(videoId = "excellent", kind = TagThresholdLearningExample.EXCELLENT)
            dao.saveLearningExamples(listOf(extra, excellent))
            val source = File.createTempFile("source-", ".mp4", app.cacheDir).apply { writeText("fixture") }
            db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = "upper", downloadType = "post",
                userName = "sample", filePath = source.path))
            db.videoTagDao().insert(VideoTagEntity("upper", "蓝"))
            val choice = ThresholdFrameChoice(app, 1, "upper", source)
            choice.select(400)
            val cache = choice.cache(app.cacheDir, choice.selection)
            val original = ImagePart(jpeg, false, 400)
            cache.write(original)
            db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = "excellent", downloadType = "post",
                userName = "sample", filePath = source.path))
            db.videoTagDao().insert(VideoTagEntity("excellent", "蓝"))
            val highlight = ThresholdFrameChoice(app, 1, "excellent", source)
            highlight.select(700)
            val highlightCache = highlight.cache(app.cacheDir, highlight.selection)
            highlightCache.write(ImagePart(jpeg, false, 700))
            val frozen = TagThresholdFrames(app.filesDir).frame(newUuid(), "upper", 1)
            frozen.parentFile!!.mkdirs()
            frozen.writeBytes(jpeg)
            val audit = ThresholdFrameAudit(app, db)
            assertTrue(audit.check(2) { _, _ -> }.isEmpty())
            val rows = audit.check(null) { _, _ -> }
            assertEquals(setOf("upper", "lower", "extra", "excellent"), rows.map { it.sample.videoId }.toSet())
            val row = rows.single { it.removable && it.sample.videoId == "upper" }
            val best = rows.single { it.removable && it.sample.videoId == "excellent" }
            assertTrue(best.sample.label.startsWith("优秀案例"))
            assertEquals("upper", row.sample.videoId)
            assertEquals(2, rows.count { FrameIssue.MISSING in it.issues })
            assertEquals(400L, choice.time)
            assertArrayEquals(jpeg, cache.read()!!.jpegBytes)
            dao.saveExamples(pair.copy(upperReason = "changed"))
            assertEquals(0, audit.remove(listOf(row)))
            dao.saveExamples(pair)
            cache.removeMatching(listOf(original))
            assertNull(cache.read())
            assertEquals(0, audit.remove(listOf(row)))
            val replacement = ImagePart(jpeg + 1.toByte(), false, 400)
            cache.write(replacement)
            assertArrayEquals(replacement.jpegBytes, cache.read()!!.jpegBytes)
            assertEquals(0, audit.remove(listOf(row)))
            cache.removeMatching(listOf(replacement))
            cache.write(original)
            assertEquals(1, audit.remove(listOf(row)))
            assertEquals(0, audit.remove(listOf(row)))
            assertNull(choice.time)
            assertNull(cache.read())
            assertFalse(choice.selection.accepts(original))
            assertEquals(700L, highlight.time)
            assertArrayEquals(jpeg, highlightCache.read()!!.jpegBytes)
            assertEquals(1, audit.remove(listOf(best)))
            assertNull(highlight.time)
            assertEquals("fixture", source.readText())
            assertArrayEquals(jpeg, frozen.readBytes())
            assertEquals(pair, dao.examples(1))
            assertEquals(setOf(extra, excellent), dao.references(1).toSet())
            assertEquals(listOf("蓝"), db.videoTagDao().getTagsForVideo("upper"))
        } finally { db.close() }
    }
}
