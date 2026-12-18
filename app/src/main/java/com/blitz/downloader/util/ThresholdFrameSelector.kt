package com.blitz.downloader.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.blitz.downloader.llm.ImagePart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

internal enum class FrameIssue(val title: String, val explanation: String) {
    BLUR("疑似模糊", "主体区域细节偏少，可能失焦或有运动模糊"),
    SCENE("疑似无关", "与视频中反复出现的场景差异较大，请结合标签判断"),
    LIGHT("曝光异常", "画面大部分过暗、过亮或缺少明暗层次"),
    MISSING("无法检查", "原视频不可读、无法解码或没有可用画面"),
}

/** 门槛选图和参考图检查共享质量指标。相似度不能推断某个标签是否成立。 */
internal object ThresholdFrameSelector {
    private const val SIDE = 96
    private const val GRID = 4

    internal class Quality(
        val palette: IntArray,
        val sharpness: Double,
        val contrast: Double,
        val clipped: Double,
        val center: Double,
        val texture: Double,
        val smeared: Boolean,
        val structure: IntArray,
    )

    /** 在统一尺寸上计算中心加权的亮度二阶差分，降低角标、字幕和黑边的影响。 */
    fun measure(pixels: IntArray): Quality {
        require(pixels.size == SIDE * SIDE)
        val luma = IntArray(pixels.size)
        val palette = IntArray(GRID * GRID * 3)
        var sum = 0.0
        var squared = 0.0
        var clipped = 0
        for (i in pixels.indices) {
            val r = pixels[i] shr 16 and 255
            val g = pixels[i] shr 8 and 255
            val b = pixels[i] and 255
            val y = (77 * r + 150 * g + 29 * b) shr 8
            luma[i] = y
            sum += y
            squared += y * y
            if (y < 12 || y > 243) clipped++
            val block = (i / SIDE * GRID / SIDE * GRID + i % SIDE * GRID / SIDE) * 3
            palette[block] += r
            palette[block + 1] += g
            palette[block + 2] += b
        }
        val area = SIDE * SIDE / (GRID * GRID)
        for (i in palette.indices) palette[i] /= area
        var detail = 0.0
        var center = 0.0
        var energy = 0.0
        var gradient = 0.0
        var dx = 0L
        var dy = 0L
        var curvatureX = 0L
        var curvatureY = 0L
        val structure = IntArray(12 * 12)
        for (i in luma.indices) structure[i / SIDE / 8 * 12 + i % SIDE / 8] += luma[i]
        for (i in structure.indices) structure[i] /= 64
        for (y in 1 until SIDE - 1) for (x in 1 until SIDE - 1) {
            val i = y * SIDE + x
            val edge = abs(4 * luma[i] - luma[i-1] - luma[i+1] - luma[i-SIDE] - luma[i+SIDE])
            val inside = x in 16..79 && y in 12..79
            val bounded = edge.coerceAtMost(90).toDouble()
            detail += bounded * if (inside) 1.0 else 0.18
            if (inside) {
                center += bounded
                energy += bounded * bounded
                gradient += abs(luma[i+1] - luma[i-1]) + abs(luma[i+SIDE] - luma[i-SIDE])
                dx += abs(luma[i] - luma[i-1])
                dy += abs(luma[i] - luma[i-SIDE])
                curvatureX += abs(2 * luma[i] - luma[i-1] - luma[i+1])
                curvatureY += abs(2 * luma[i] - luma[i-SIDE] - luma[i+SIDE])
            }
        }
        val mean = sum / pixels.size
        // 方向上有足够的明暗变化才判拖影，防止误伤只有一个方向纹理的画面。
        fun soft(delta: Long, curvature: Long) = delta > 64 * 68 * 2 && curvature < 0.38 * delta
        return Quality(palette, detail / pixels.size, sqrt((squared / pixels.size - mean * mean).coerceAtLeast(0.0)),
            clipped.toDouble() / pixels.size, center / (64 * 68),
            sqrt(energy / (64 * 68)) * (gradient / (64 * 68 * 8.0)).coerceAtMost(1.0),
            soft(dx, curvatureX) || soft(dy, curvatureY), structure)
    }

    fun measure(bitmap: Bitmap): Quality {
        val small = Bitmap.createScaledBitmap(bitmap, SIDE, SIDE, true)
        return try {
            val pixels = IntArray(SIDE * SIDE)
            small.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
            measure(pixels)
        } finally {
            if (small !== bitmap) small.recycle()
        }
    }

    fun distance(a: Quality, b: Quality) =
        a.palette.indices.sumOf { abs(a.palette[it] - b.palette[it]) }.toDouble() / a.palette.size

    fun similar(a: Quality, b: Quality): Boolean =
        distance(a,b) < 9 && a.structure.indices.sumOf { abs(a.structure[it] - b.structure[it]) } < 7 * a.structure.size

    fun Quality.visible() = clipped <= 0.65 && contrast >= 10

    // 同片基准只能抬高最低要求。即使整段失焦，也不以其中相对最好的一帧凑数。
    fun Quality.clear(typical: Double = 0.0) = visible() && !smeared && center >= 1.5 && texture >= 2.5 &&
        sharpness >= (typical * 0.42).coerceIn(1.1, 4.0)

    fun typical(samples: List<Quality>): Double {
        val sorted = samples.filter { it.visible() }.map { it.sharpness }.sorted()
        return sorted.getOrNull(sorted.size * 3 / 4) ?: 0.0
    }

    fun issues(bytes: ByteArray, samples: List<Quality>): Set<FrameIssue> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return setOf(FrameIssue.MISSING)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 768) options.inSampleSize *= 2
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return setOf(FrameIssue.MISSING)
        return try { issues(measure(bitmap), samples) } finally { bitmap.recycle() }
    }

    /** 同一作品的历史图共用少量场景样本，不运行人脸检测，也不生成新的参考图。 */
    suspend fun sceneSamples(context: Context, source: Uri): List<Quality> {
        val reader = MediaMetadataRetriever()
        return try {
            reader.setDataSource(context, source)
            val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?.takeIf { it > 0 } ?: return emptyList()
            (1..8).mapNotNull { i ->
                currentCoroutineContext().ensureActive()
                val us = duration * i * 1000 / 9
                val bitmap = if (Build.VERSION.SDK_INT >= 27)
                    reader.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, 192, 192)
                else reader.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
                bitmap?.let { try { measure(it) } finally { it.recycle() } }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { reader.release() }
        }
    }

    fun issues(frame: Quality, samples: List<Quality>): Set<FrameIssue> = buildSet {
        if (!frame.visible()) {
            add(FrameIssue.LIGHT)
            return@buildSet
        }
        val visible = samples.filter { it.visible() }
        if (!frame.clear(typical(visible))) add(FrameIssue.BLUR)
        // 没有多数场景时不把正常的多镜头视频误判为无关。
        if (visible.size >= 5 && visible.count { distance(frame, it) < 40 } * 4 <= visible.size &&
            visible.any { center ->
                distance(frame, center) >= 48 &&
                    visible.count { distance(center, it) < 32 } * 2 > visible.size
            }) add(FrameIssue.SCENE)
    }

    /** 相似度用分区平均颜色计算。先剔除明显失焦、近乎空白的帧，再比较场景覆盖和细节。 */
    fun rank(frames: List<Quality>, faces: Map<Int, Float>): List<Int> {
        val baseline = typical(frames)
        val visible = frames.indices.filter { frames[it].clear(baseline) }
        val best = visible.maxOfOrNull { frames[it].sharpness } ?: return emptyList()
        return visible.sortedByDescending { index ->
            val frame = frames[index]
            val similar = visible.sumOf { other ->
                (1.0 - distance(frame, frames[other]) / 40.0).coerceAtLeast(0.0)
            } / visible.size
            val face = faces[index] ?: 0f
            val subject = when {
                face > 0.35f -> -0.12
                face > 0f -> 0.12
                else -> 0.0
            }
            val middle = 1.0 - abs(2 * index + 1 - frames.size).toDouble() / frames.size
            0.48 * similar + 0.29 * frame.sharpness / best.coerceAtLeast(1.0) +
                0.1 * (frame.contrast / 50).coerceAtMost(1.0) + 0.08 * middle + subject - 0.25 * frame.clipped
        }
    }

    /** 每个样例限量解码，避免一段视频的多个采样点反复取到同一个同步帧。 */
    fun extract(source: File, pinnedMs: Long?, limit: Int,
                accept: (ImagePart) -> Boolean = { true },
                inspect: ((List<Quality>) -> Unit)? = null): List<ImagePart> {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(source.path)
            val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?.takeIf { it > 0 } ?: return emptyList()
            val pinned = if (pinnedMs != null) {
                if (pinnedMs !in 0 until duration) return emptyList()
                val bytes = VideoFrameExtractor.frameAt(reader, pinnedMs) ?: return emptyList()
                ImagePart(bytes, false, pinnedMs)
            } else null
            if (pinned != null) {
                // 手选只需要对照帧，不替换用户选择。
                inspect?.invoke((1..8).map { duration * it / 9 }.mapNotNull { ms ->
                    val bitmap = if (Build.VERSION.SDK_INT >= 27) reader.getScaledFrameAtTime(
                        ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST, 192, 192)
                    else reader.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
                    bitmap?.let { try { measure(it) } finally { it.recycle() } }
                })
                return listOf(pinned)
            }
            return KeyFrameSelector.extract(reader, duration, limit, true, accept, inspect).frames
        } catch (_: Exception) {
            return emptyList()
        } finally {
            runCatching { reader.release() }
        }
    }
}
