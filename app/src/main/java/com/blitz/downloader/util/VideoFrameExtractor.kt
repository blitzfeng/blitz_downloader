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
import kotlin.math.abs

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
 * 按视频时长均匀抽取同步帧，在人脸检测前按像素去重。优先选取清晰人脸，同时为不同时间段
 * 和相对宽的取景保留名额。独立同步帧过少时，只补采少量普通帧。
 *
 * 抽帧/解码失败、文件不存在时返回空列表，不抛异常——调用方在没有关键帧时仍应能只用封面图
 * 发起请求，对应 spec"视频本地文件已丢失"的降级场景。**必须在 IO 线程调用。**
 *
 * 不做旋转修正：ML Kit/多模态视觉模型即使拿到未旋转的画面通常仍能正确识别人脸和内容，
 * 这里不像 [MediaOrientationProbe] 那样要求精确的呈现宽高用于分包决策，属于可接受的简化。
 */
object VideoFrameExtractor {

    private const val TAG = "VideoFrameExtractor"

    /** 候选帧数量下限，即使短视频也至少均匀采样这么多个时间点。 */
    private const val MIN_CANDIDATES = 12

    /** 候选帧数量上限，避免长视频产生过多候选拖慢抽帧与人脸检测。 */
    private const val MAX_CANDIDATES = 20

    /** 每隔这么多毫秒规划一个候选采样点，用于按时长动态决定候选帧数量。 */
    private const val CANDIDATE_INTERVAL_MS = 2500L

    /** 最终上传张数上限（不含封面，封面由调用方单独提供；从 10 张下调至 8 张以降低冗余与 token 消耗）。 */
    private const val MAX_FINAL_FRAMES = 8
    private const val MAX_FRAMES_WITH_THRESHOLD_REFERENCES = 6
    private const val GENERAL_FRAME_SLOTS = 2

    /**
     * 上传前统一缩放到的最长边。**真机验证过：这个值对 token 消耗没有影响**——
     * `GeminiPart.mediaResolution` 的 token 成本按档位固定分配（MEDIUM≈580 token/图，与图片实际
     * 像素尺寸无关，512→384 前后 `usageMetadata.promptTokenCount` 不变），所以别指望靠继续调小
     * 这个值省 token，它只影响上传体积/网络耗时。**真正影响 token 总量的是张数（[MAX_FINAL_FRAMES]）
     * 和每张图的档位比例**（`GeminiProvider.generateTagSuggestion` 里 MEDIUM/LOW 的分配逻辑）。
     * 保留在 384 是因为缩图本身仍有省流量的价值，不是因为它省了 token。
     */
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
    ): VideoFrameExtraction {
        val limit = if (hasThresholdReferences) MAX_FRAMES_WITH_THRESHOLD_REFERENCES else MAX_FINAL_FRAMES
        return extract(limit, onStage) { setDataSource(context, uri) }
    }

    private data class TimedFrame(val timeMs: Long, val bitmap: Bitmap)

    private fun extract(
        limit: Int,
        onStage: ((String) -> Unit)?,
        open: MediaMetadataRetriever.() -> Unit,
    ): VideoFrameExtraction {
        onStage?.invoke("候选帧解码")
        val retriever = MediaMetadataRetriever()
        val candidates = mutableListOf<TimedFrame>()
        var decodedCount = 0
        var fallbackAttempts = 0

        fun decode(timeMs: Long, mode: Int) {
            val bitmap = runCatching { retriever.getFrameAtTime(timeMs * 1000, mode) }.getOrNull() ?: return
            decodedCount++
            if (candidates.any { it.bitmap.sameAs(bitmap) }) {
                bitmap.recycle()
            } else {
                candidates += TimedFrame(timeMs, bitmap)
            }
        }

        return try {
            retriever.open()
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
            if (durationMs == null || durationMs <= 0) return VideoFrameExtraction()

            val candidateCount = (durationMs / CANDIDATE_INTERVAL_MS).toInt().coerceIn(MIN_CANDIDATES, MAX_CANDIDATES)
            for (i in 0 until candidateCount) {
                val timeMs = durationMs * (i + 1) / (candidateCount + 1)
                decode(timeMs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            for (timeMs in fallbackTimes(durationMs, candidates.size)) {
                fallbackAttempts++
                decode(timeMs, MediaMetadataRetriever.OPTION_CLOSEST)
                if (candidates.size >= 2) break
            }
            val duplicateCount = decodedCount - candidates.size
            if (candidates.isEmpty()) {
                return VideoFrameExtraction(decodedCount = decodedCount, fallbackAttempts = fallbackAttempts)
            }
            val bitmaps = candidates.sortedBy { it.timeMs }.map { it.bitmap }

            onStage?.invoke("人脸检测")
            val faceFrames = FaceFrameSelector.selectFaceFrames(bitmaps, bitmaps.size)
            val faceIndices = faceFrames.map { it.index }.toSet()

            onStage?.invoke("帧选择、缩放和压缩")
            val frames = selectFrameIndices(bitmaps.size, faceFrames, limit).map { index ->
                val bytes = encodeScaledFrame(bitmaps[index])
                ImagePart(jpegBytes = bytes, hasFace = index in faceIndices)
            }
            VideoFrameExtraction(frames, decodedCount, duplicateCount, fallbackAttempts)
        } catch (e: Exception) {
            Log.w(TAG, "视频抽帧失败", e)
            VideoFrameExtraction(
                decodedCount = decodedCount,
                duplicateCount = decodedCount - candidates.size,
                fallbackAttempts = fallbackAttempts,
            )
        } finally {
            candidates.forEach { it.bitmap.recycle() }
            runCatching { retriever.release() }
        }
    }

    internal fun fallbackTimes(durationMs: Long, uniqueSyncFrames: Int): List<Long> =
        if (uniqueSyncFrames >= 2 || durationMs <= 0) emptyList()
        else listOf(durationMs / 3, durationMs * 2 / 3).distinct()

    /** 优先选清晰人脸，其余名额按时间分段选择，优先采用人脸占比较小的画面。 */
    internal fun selectFrameIndices(
        frameCount: Int,
        faces: List<FaceFrameSelector.ScoredFrame>,
        limit: Int,
    ): List<Int> {
        val count = minOf(frameCount, limit)
        if (count <= 0) return emptyList()
        val generalSlots = minOf(GENERAL_FRAME_SLOTS, count - 1)
        val preferred = faces.take(count - generalSlots).map { it.index }
        val remaining = (0 until frameCount).filterNot { it in preferred }
        val slots = count - preferred.size
        if (slots == 0) return preferred
        if (remaining.size <= slots) return preferred + remaining

        val faceScores = faces.associate { it.index to it.score }
        return preferred + List(slots) { slot ->
            val start = slot * remaining.size / slots
            val end = (slot + 1) * remaining.size / slots
            val center = remaining[(start + end - 1) / 2]
            remaining.subList(start, end).minWith(
                compareBy<Int> { faceScores[it] ?: 0f }.thenBy { abs(it - center) },
            )
        }
    }

    internal fun uniqueRequestFrames(cover: ImagePart, frames: List<ImagePart>): List<ImagePart> = buildList {
        for (frame in frames) {
            if (frame.jpegBytes.contentEquals(cover.jpegBytes)) continue
            if (none { frame.jpegBytes.contentEquals(it.jpegBytes) }) add(frame)
        }
    }

    /**
     * 压缩封面图，供 AI 建议标签请求使用——实验性：封面此前是原始下载文件（接口返回的完整尺寸
     * JPEG/WEBP）未经任何压缩直接上传，走 [BitmapFactory] 解码后复用与关键帧同一套
     * [MAX_DIMENSION]/[JPEG_QUALITY] 参数，验证能否进一步压 token。**调用方需要在这个和
     * "直接读原始字节"之间做取舍——本函数只提供能力，不改变调用方原有行为。**
     * 解码失败（文件损坏/格式不支持/OOM）返回 `null`，调用方应退回读原始字节而非让整次请求失败。
     */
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

    private fun scaledCover(bitmap: Bitmap): ByteArray = try {
        encodeScaledFrame(bitmap)
    } finally { bitmap.recycle() }

    private fun encodeScaledFrame(bitmap: Bitmap): ByteArray {
        val resized = resizeToMaxDimension(bitmap, MAX_DIMENSION)
        return try { compressJpeg(resized) } finally { if (resized !== bitmap) resized.recycle() }
    }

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
