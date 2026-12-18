package com.blitz.downloader.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.blitz.downloader.llm.ImagePart
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException

internal data class VideoFrameExtraction(
    val frames: List<ImagePart> = emptyList(),
    val decodedCount: Int = 0,
    val duplicateCount: Int = 0,
    val fallbackAttempts: Int = 0,
)

/**
 * 为 AI 建议标签抽取视频关键帧（不含封面，封面由调用方单独提供），复用 [MediaOrientationProbe]
 * 已经在用的 `MediaMetadataRetriever` API。
 *
 * 按时长分段比较小图，在清晰的不同画面中兼顾主体和时间覆盖。候选不写磁盘。
 * 抽帧/解码失败、文件不存在时返回空列表，不抛异常——调用方在没有关键帧时仍应能只用封面图
 * 发起请求，对应 spec"视频本地文件已丢失"的降级场景。**必须在 IO 线程调用。**
 *
 * 不做旋转修正：ML Kit/多模态视觉模型即使拿到未旋转的画面通常仍能正确识别人脸和内容，
 * 这里不像 [MediaOrientationProbe] 那样要求精确的呈现宽高用于分包决策，属于可接受的简化。
 */
object VideoFrameExtractor {

    private const val TAG = "VideoFrameExtractor"

    private const val MAX_FINAL_FRAMES = 8
    private const val MAX_FRAMES_WITH_THRESHOLD_REFERENCES = 6

    // 仅用于封面和选帧预览。
    private const val MAX_DIMENSION = 384

    private const val JPEG_QUALITY = 80

    fun extract(file: File, onStage: ((String) -> Unit)? = null): List<ImagePart> {
        if (!file.isFile) return emptyList()
        return extract(MAX_FINAL_FRAMES, onStage) { setDataSource(file.absolutePath) }.frames
    }

    fun extract(context: Context, uri: Uri, onStage: ((String) -> Unit)?): List<ImagePart> =
        extractForAnalysis(context, uri, hasThresholdReferences = false, onStage).frames

    internal fun extractForAnalysis(
        context: Context,
        uri: Uri,
        hasThresholdReferences: Boolean,
        onStage: ((String) -> Unit)?,
        picks: List<FramePick> = emptyList(),
        alternate: Boolean = false,
        check: () -> Unit = {},
    ): VideoFrameExtraction {
        val limit = if (hasThresholdReferences) MAX_FRAMES_WITH_THRESHOLD_REFERENCES else MAX_FINAL_FRAMES
        return extract(limit, onStage, picks, check, alternate) { setDataSource(context, uri) }
    }

    private fun extract(
        limit: Int, onStage: ((String) -> Unit)?, picks: List<FramePick> = emptyList(),
        check: () -> Unit = {}, alternate: Boolean = false, open: MediaMetadataRetriever.() -> Unit,
    ): VideoFrameExtraction {
        onStage?.invoke("候选帧解码")
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.open()
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it > 0 } ?: return VideoFrameExtraction()
            if (picks.isNotEmpty()) {
                val frames = FramePick.limited(picks, limit).mapNotNull { pick ->
                    check()
                    if (pick.ms !in 0 until duration) return@mapNotNull null
                    frameAt(retriever, pick.ms)?.let { ImagePart(it, pick.face, pick.ms) }
                }
                if (frames.isNotEmpty()) return VideoFrameExtraction(frames, frames.size)
            }
            KeyFrameSelector.extract(retriever, duration, limit, stage = onStage, alternate = alternate, check = check)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "视频抽帧失败", e)
            VideoFrameExtraction()
        } finally { runCatching { retriever.release() } }
    }

    internal fun uniqueRequestFrames(cover: ImagePart, frames: List<ImagePart>): List<ImagePart> = buildList {
        for (frame in frames) {
            if (frame.jpegBytes.contentEquals(cover.jpegBytes)) continue
            if (none { frame.jpegBytes.contentEquals(it.jpegBytes) }) add(frame)
        }
    }

    /** 封面保留独立的尺寸及质量，解码失败时由调用方回退。 */
    fun compressCoverImage(file: File): ByteArray? = runCatching {
        val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: return@runCatching null
        scaledCover(bitmap)
    }.getOrNull()

    /** 恢复记录可以只有视频；取一帧作为本次请求的封面，保留原媒体文件。 */
    fun analysisCover(context: Context, cover: Uri?, video: Uri?): ByteArray? {
        val image = cover?.let { uri ->
            runCatching { context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } }.getOrNull()
        }
        if (image != null) return scaledCover(image)
        val frame = video?.let { uri ->
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } catch (_: Exception) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
        return frame?.let(::scaledCover) ?: cover?.let { uri ->
            runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
        }
    }

    internal fun frameAt(reader: MediaMetadataRetriever, ms: Long): ByteArray? = try {
        reader.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)?.let {
            try { AiFrameImage.encode(it) } finally { it.recycle() }
        }
    } catch (_: Exception) { null }

    private fun scaledCover(bitmap: Bitmap): ByteArray = try {
        val resized = resizeToMaxDimension(bitmap, MAX_DIMENSION)
        try { compressJpeg(resized) } finally { if (resized !== bitmap) resized.recycle() }
    } finally { bitmap.recycle() }

    internal fun scaleAndRelease(bitmap: Bitmap): Bitmap =
        resizeToMaxDimension(bitmap, MAX_DIMENSION).also { if (it !== bitmap) bitmap.recycle() }

    private fun resizeToMaxDimension(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val longestSide = maxOf(bitmap.width, bitmap.height)
        if (longestSide <= maxDimension) return bitmap
        val scale = maxDimension.toFloat() / longestSide
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun compressJpeg(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream().use { stream ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
            stream.toByteArray()
        }
}
