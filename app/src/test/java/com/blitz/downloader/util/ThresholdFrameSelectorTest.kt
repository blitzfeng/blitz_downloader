package com.blitz.downloader.util

import com.blitz.downloader.activity.frameTime
import org.junit.Assert.*
import org.junit.Test

class ThresholdFrameSelectorTest {
    private fun pattern(level: Int, detail: Int) = ThresholdFrameSelector.measure(IntArray(96 * 96) { i ->
        val gray = level + if ((i % 96 / 4 + i / 96 / 4) % 2 == 0) detail else -detail
        gray * 0x010101
    })

    @Test fun blankAndClippedFramesAreRejected() {
        val white = IntArray(96 * 96) { if (it % 100 == 0) 0 else 0xffffff }
        val input = listOf(pattern(0, 0), pattern(120, 0), ThresholdFrameSelector.measure(white))
        assertTrue(ThresholdFrameSelector.rank(input, mapOf(0 to 0.3f)).isEmpty())
    }

    @Test fun clearSceneBeatsBlurredFaceAndIsolatedCut() {
        val blur = ThresholdFrameSelector.measure(IntArray(96 * 96) { (60 + it % 96) * 0x010101 })
        val input = listOf(blur, pattern(110, 18), pattern(210, 42), pattern(111, 19), pattern(108, 20))
        val ranked = ThresholdFrameSelector.rank(input, mapOf(0 to 0.32f))
        assertFalse(0 in ranked)
        assertTrue(ranked.first() in listOf(1, 3, 4))
    }

    @Test fun similarFramesPreferSubjectWithoutExtremeCloseup() {
        val input = List(3) { pattern(124, 24) }
        assertEquals(listOf(2, 0, 1), ThresholdFrameSelector.rank(input, mapOf(1 to 0.62f, 2 to 0.08f)))
        assertEquals(1, ThresholdFrameSelector.rank(input, emptyMap()).first())
    }

    @Test fun pickerDisplaysReadableTimeIncludingFractions() {
        assertEquals("00:00.000", frameTime(0))
        assertEquals("01:02.125", frameTime(62125))
        assertEquals("100:00.005", frameTime(6000005))
    }

    @Test fun auditFlagsBlurAndExposureSeparately() {
        val samples = List(8) { pattern(110, 22) }
        val soft = ThresholdFrameSelector.measure(IntArray(96 * 96) { (60 + it % 96) * 0x010101 })
        assertEquals(setOf(FrameIssue.BLUR), ThresholdFrameSelector.issues(soft, samples))
        assertEquals(setOf(FrameIssue.LIGHT), ThresholdFrameSelector.issues(pattern(255, 0), samples))
        assertTrue(ThresholdFrameSelector.issues(samples.first(), samples).isEmpty())
    }

    @Test fun sceneFlagRequiresASeparatedMajority() {
        val cut = pattern(200, 20)
        val dominant = List(8) { pattern(88 + it, 20) }
        assertEquals(setOf(FrameIssue.SCENE), ThresholdFrameSelector.issues(cut, dominant + cut))
        assertTrue(ThresholdFrameSelector.issues(cut, dominant.take(3)).isEmpty())
        val mixed = listOf(45, 50, 100, 110, 155, 160).map { pattern(it, 20) }
        assertTrue(ThresholdFrameSelector.issues(cut, mixed).isEmpty())
    }
}
