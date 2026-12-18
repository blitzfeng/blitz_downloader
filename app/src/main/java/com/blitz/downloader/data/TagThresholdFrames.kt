package com.blitz.downloader.data

import android.util.AtomicFile
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.util.VideoFrameExtractor
import com.blitz.downloader.util.ThresholdFrameSelector
import java.io.File

internal class TagThresholdFrames(filesDir: File) {
    private val directory = File(filesDir, "tag-threshold-frames")

    fun frame(reviewId: String, code: String, index: Int) = File(directory, "$reviewId/$code-$index.jpg")

    fun freeze(reviewId: String, code: String, source: File?, alreadyCompared: Boolean,
               reference: ThresholdFrameChoice? = null): List<ImagePart> {
        val marker = File(directory, "$reviewId/$code.count")
        if (marker.isFile) {
            val count = AtomicFile(marker).readFully().decodeToString().toInt()
            return (1..count).map { ImagePart(AtomicFile(frame(reviewId, code, it)).readFully(), hasFace = false) }
        }
        check(!alreadyCompared) { "这次优选的关键帧已丢失，请开启新一轮" }
        val chosen = when {
            source == null -> emptyList()
            reference != null -> reference.selection.let {
                ThresholdFrameSelector.extract(source, it.pinned, 2, it::accepts)
            }
            else -> {
                val extracted = VideoFrameExtractor.extract(source)
                val first = extracted.firstOrNull { it.hasFace } ?: extracted.firstOrNull()
                val others = extracted.filterNot { it.jpegBytes.contentEquals(first?.jpegBytes) }
                listOfNotNull(first, others.lastOrNull { !it.hasFace } ?: others.lastOrNull())
            }
        }
        chosen.forEachIndexed { index, image -> write(frame(reviewId, code, index + 1), image.jpegBytes) }
        write(marker, chosen.size.toString().encodeToByteArray())
        return chosen
    }

    private fun write(destination: File, bytes: ByteArray) {
        val file = AtomicFile(destination)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Throwable) {
            file.failWrite(output)
            throw error
        }
    }
}
