package com.blitz.downloader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.ThresholdFrameChoice
import com.blitz.downloader.util.AiFrameImage
import com.blitz.downloader.util.EvidenceFileManager
import com.blitz.downloader.util.ThresholdFrameSelector
import com.blitz.downloader.util.VideoFrameExtractor
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AiFrameImageTest {
    private fun size(bytes: ByteArray): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        return options.outWidth to options.outHeight
    }

    @Test fun scaleAndReuse() {
        val test = InstrumentationRegistry.getInstrumentation()
        val app = test.targetContext
        val previous = AppSettings.aiImageDivisor(app)
        val source = Bitmap.createBitmap(1081, 1921, Bitmap.Config.ARGB_8888)
        val video = File.createTempFile("frame", ".mp4", app.cacheDir)
        val cover = File.createTempFile("cover", ".jpg", app.cacheDir)
        try {
            test.context.assets.open("recovery-pattern.mp4").use { input -> video.outputStream().use(input::copyTo) }
            cover.writeBytes(AiFrameImage.encode(source, 1))
            val baseline = VideoFrameExtractor.compressCoverImage(cover)!!
            val keys = mutableSetOf<String>()
            var full = 0 to 0
            for (d in listOf(1, 2, 4)) {
                AppSettings.setAiImageDivisor(app, d)
                assertEquals(d, AppSettings.aiImageDivisor(app))
                keys += ThresholdFrameChoice(app, 1, "test", video).cacheKey(null)
                val bytes = AiFrameImage.encode(source)
                assertEquals(1081 / d to 1921 / d, size(bytes))
                assertArrayEquals(baseline, VideoFrameExtractor.compressCoverImage(cover))
                val path = EvidenceFileManager.saveDownscaledEvidenceFrame("scale-test", 1, bytes, app.cacheDir)!!
                assertArrayEquals(bytes, File(app.cacheDir, path).readBytes())
                assertSame(bytes, AiFrameImage.forRequest(bytes))
                assertSame(bytes, AiFrameImage.forRequest(bytes, 1))
                assertEquals(270 to 480, size(AiFrameImage.forRequest(bytes, 4)))
                val pinned = ThresholdFrameSelector.extract(video, 0L, 1).single()
                if (d == 1) full = size(pinned.jpegBytes)
                val expected = full.first / d to full.second / d
                assertEquals(expected, size(pinned.jpegBytes))
                assertEquals(expected, size(ThresholdFrameSelector.extract(video, null, 1).single().jpegBytes))
                assertEquals(expected, size(VideoFrameExtractor.extract(video).first().jpegBytes))
            }
            assertEquals(3, keys.size)
        } finally {
            AppSettings.setAiImageDivisor(app, previous)
            source.recycle()
            video.delete()
            cover.delete()
            EvidenceFileManager.deleteEvidenceFiles("scale-test", app.cacheDir)
        }
    }
}
