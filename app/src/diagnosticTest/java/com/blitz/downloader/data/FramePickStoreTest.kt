package com.blitz.downloader.data

import android.net.Uri
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.util.FramePick
import com.blitz.downloader.util.FramePickStore
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = DiagnosticLearningApp::class, manifest = Config.NONE)
class FramePickStoreTest {
    @Test fun choicesAreSmallReplaceableAndBoundToOneVideoRevision() {
        val app = BlitzApp.instance
        val video = File(app.cacheDir, "video-test.mp4").apply { writeText("fixture") }
        val uri = Uri.fromFile(video)
        val store = FramePickStore(app, "one")
        val revision = requireNotNull(store.revision(uri))
        val points = listOf(FramePick(0, true), FramePick(2000, false, true))
        assertTrue(store.load(uri).isEmpty())
        store.save(uri, revision, points)
        assertEquals(points, FramePickStore(app, "one").load(uri))
        assertTrue(FramePickStore(app, "other").load(uri).isEmpty())
        assertTrue(runCatching { store.save(uri, revision, points + points) }.isFailure)
        store.save(uri, revision, points.take(1))
        assertEquals(points.take(1), store.load(uri))
        val state = app.getSharedPreferences("video-frame-picks", 0).all
        assertEquals(1, state.size)
        assertTrue(state.values.single().toString().length < 150)
        video.writeText("different source")
        assertTrue(store.load(uri).isEmpty())
        assertTrue(runCatching { store.save(uri, revision, points) }.isFailure)
        store.save(uri, requireNotNull(store.revision(uri)), points)
        store.reset()
        assertTrue(store.load(uri).isEmpty())
    }
}
