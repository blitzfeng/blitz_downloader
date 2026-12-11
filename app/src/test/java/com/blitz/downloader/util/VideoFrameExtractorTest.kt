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

    @Test
    fun frameSelection_reservesWiderFramesEvenWhenAllCandidatesContainFaces() {
        val faces = listOf(
            FaceFrameSelector.ScoredFrame(3, .9f),
            FaceFrameSelector.ScoredFrame(2, .8f),
            FaceFrameSelector.ScoredFrame(4, .7f),
            FaceFrameSelector.ScoredFrame(5, .6f),
            FaceFrameSelector.ScoredFrame(1, .2f),
            FaceFrameSelector.ScoredFrame(6, .17f),
            FaceFrameSelector.ScoredFrame(0, .1f),
            FaceFrameSelector.ScoredFrame(7, .09f),
        )
        assertEquals(listOf(3, 2, 4, 5, 0, 7), VideoFrameExtractor.selectFrameIndices(8, faces, 6))
    }

    @Test
    fun frameSelection_withoutFacesUsesSeveralTimeRanges() {
        assertEquals(listOf(0, 3, 5, 8), VideoFrameExtractor.selectFrameIndices(10, emptyList(), 4))
        assertEquals(listOf(0, 1), VideoFrameExtractor.selectFrameIndices(2, emptyList(), 6))
        assertTrue(VideoFrameExtractor.selectFrameIndices(0, emptyList(), 6).isEmpty())
    }

    @Test
    fun fallbackOnlyProbesTwoTimesWhenThereAreTooFewUniqueSyncFrames() {
        assertEquals(listOf(1822L, 3644L), VideoFrameExtractor.fallbackTimes(5467, 0))
        assertEquals(listOf(1822L, 3644L), VideoFrameExtractor.fallbackTimes(5467, 1))
        assertTrue(VideoFrameExtractor.fallbackTimes(5467, 2).isEmpty())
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
