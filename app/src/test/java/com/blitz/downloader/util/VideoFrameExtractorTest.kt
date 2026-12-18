package com.blitz.downloader.util

import com.blitz.downloader.llm.ImagePart
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoFrameExtractorTest {

    @Test
    fun extract_fileDoesNotExist_returnsEmptyListWithoutTouchingMediaFramework() {
        // 文件不存在时应在触碰 MediaMetadataRetriever（Android 框架类，纯 JVM 测试用不了）之前
        // 就提前返回——这条早退路径本身就是"抽帧失败不阻断整个建议流程"的降级保证。
        val result = VideoFrameExtractor.extract(File("/definitely/not/a/real/path.mp4"))
        assertTrue(result.isEmpty())
    }

    private fun sample(ms: Long, level: Int, detail: Int = 22) = KeyFrameSelector.Sample(ms,
        ThresholdFrameSelector.measure(IntArray(96 * 96) { i ->
            val sign = if ((i % 96 / 4 + i / 96 / 4) % 2 == 0) 1 else -1
            (level + detail * sign) * 0x010101
        }))

    @Test fun allBlurredOrBlankDoesNotFillSlotsEvenWithLargeFaces() {
        val inputs = listOf(sample(0, 5, 0), sample(100, 233, 0), sample(300, 100, 0))
        assertTrue(KeyFrameSelector.shortlist(inputs, 0.0).isEmpty())
        assertTrue(KeyFrameSelector.rank(inputs, listOf(FaceFrameSelector.ScoredFrame(1, .9f)), 500, false).isEmpty())
        assertTrue(ThresholdFrameSelector.rank(inputs.map { it.quality }, emptyMap()).isEmpty())
    }

    @Test fun sharpSubtitlesCannotRescueSoftCenter() {
        val blurred = ThresholdFrameSelector.measure(IntArray(96 * 96) { i ->
            val x = i % 96
            val y = i / 96
            val value = if (y > 80 || x < 12 || x > 85) (if (i % 2 == 0) 24 else 230) else 70 + x
            value * 0x010101
        })
        assertTrue(blurred.sharpness > 4)
        assertTrue(FrameIssue.BLUR in ThresholdFrameSelector.issues(blurred, emptyList()))
        assertTrue(ThresholdFrameSelector.rank(listOf(blurred), mapOf(0 to .9f)).isEmpty())
    }

    @Test fun strongDetailInOneDirectionDoesNotHideMotionBlur() {
        fun stripe(smear: Boolean) = ThresholdFrameSelector.measure(IntArray(96 * 96) { i ->
            val y = i / 96
            val x = i % 96
            val base = if (y / 5 % 2 == 0) 160 else 96
            val offset = if (smear) (50 * kotlin.math.sin(x * Math.PI / 16)).toInt() else 0
            (base + offset) * 0x010101
        })
        assertTrue(FrameIssue.BLUR in ThresholdFrameSelector.issues(stripe(true), emptyList()))
        assertTrue(ThresholdFrameSelector.issues(stripe(false), emptyList()).isEmpty())
    }

    @Test fun nearDuplicatesKeepSharperImageAndWideFrameSurvives() {
        val samples = listOf(sample(100, 100, 12), sample(200, 102, 23), sample(500, 172))
        assertEquals(listOf(1, 2), KeyFrameSelector.shortlist(samples, 0.0))
        val distinct = listOf(sample(100, 90, 24), sample(200, 140, 23), sample(500, 172))
        val faces = listOf(FaceFrameSelector.ScoredFrame(0, .28f, 15.0),
            FaceFrameSelector.ScoredFrame(1, .32f, 12.0))
        assertEquals(listOf(0, 2, 1), KeyFrameSelector.rank(distinct, faces, 550, false))
        val soft = listOf(FaceFrameSelector.ScoredFrame(0, .30f, 0.3))
        for (threshold in listOf(true, false)) {
            assertTrue(0 !in KeyFrameSelector.rank(distinct, soft, 550, threshold))
        }
    }

    @Test fun samplingUsesBoundedOrdinaryFramesAndLocalAlternatives() {
        assertEquals(listOf(24, 36, 48, 60), listOf(10000L, 30000L, 60000L, 60001L).map {
            KeyFrameSelector.times(it).size
        })
        assertTrue(KeyFrameSelector.times(0).isEmpty())
        assertEquals(listOf(0L), KeyFrameSelector.times(1))
        val normal = KeyFrameSelector.times(9000)
        assertTrue(normal.intersect(KeyFrameSelector.times(9000, true).toSet()).isEmpty())
        val probes = KeyFrameSelector.neighbors(9000, normal.map { sample(it, 100, 0) })
        assertEquals(8, probes.size)
        assertTrue(probes.all { (s, ms) -> ms in 0L..8999L && kotlin.math.abs(ms - s.ms) <= 220 })
        assertTrue(KeyFrameSelector.neighbors(9000, normal.map { sample(it, 100) }).isEmpty())
    }

    @Test fun manualPickSurvivesReducedLimitInDisplayOrder() {
        val points = List(8) { FramePick(it.toLong(), false, it == 7) }
        assertEquals(listOf(0L,1L,2L,3L,4L,7L), FramePick.limited(points, 6).map { it.ms })
    }

    @Test
    fun requestFramesRemoveCoverAndRepeatedJpegsWithoutChangingRemainingOrder() {
        val cover = ImagePart(byteArrayOf(1, 2), false)
        val repeated = ImagePart(byteArrayOf(4, 5), true)
        val other = ImagePart(byteArrayOf(4, 6), false)
        val frames = listOf(ImagePart(cover.jpegBytes.copyOf(), true), repeated) +
            List(4) { ImagePart(repeated.jpegBytes.copyOf(), true) } + other

        assertEquals(listOf(repeated, other), VideoFrameExtractor.uniqueRequestFrames(cover, frames))
        assertTrue(VideoFrameExtractor.uniqueRequestFrames(cover, listOf(cover)).isEmpty())
    }
}
