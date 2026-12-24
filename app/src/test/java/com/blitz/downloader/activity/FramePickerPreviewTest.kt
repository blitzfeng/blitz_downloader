package com.blitz.downloader.activity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FramePickerPreviewTest {
    @Test fun draggingKeepsMovingButReleaseRequiresExactImage() {
        val moving = FrameTarget(200, true)
        val final = FrameTarget(200, false)
        assertTrue(moving.accepts(FrameTarget(100, true)))
        assertFalse(final.accepts(moving))
        assertFalse(final.accepts(FrameTarget(199, false)))
        assertTrue(final.accepts(final))
    }

    @Test fun slowDecoderSkipsQueuedPositionsAndDropsLateThumbnail() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        var target = FrameTarget(1, true)
        val decoded = mutableListOf<FrameTarget>()
        val displayed = mutableListOf<FrameTarget>()
        withTimeout(5000) {
            flow<FrameTarget?> {
                emit(target)
                started.await()
                for (ms in 2L..100L) emit(FrameTarget(ms, true))
                target = FrameTarget(100, false)
                emit(target)
                released.complete(Unit)
            }.readFrames({ target }, {
                decoded.add(it)
                started.complete(Unit)
                released.await()
                it
            }) { _, image -> displayed.add(image) }
        }
        assertEquals(listOf(FrameTarget(1, true), FrameTarget(100, false)), decoded)
        assertEquals(listOf(FrameTarget(100, false)), displayed)
    }

    @Test fun playingRejectsEvenAnExactFrameThatArrivesLate() = runBlocking {
        var target: FrameTarget? = FrameTarget(450, false)
        var decoded = false
        flowOf(target).readFrames({ target }, {
            decoded = true
            target = null
        }) { _, _ -> error("播放中不能覆盖视频") }
        assertTrue(decoded)
    }
}
