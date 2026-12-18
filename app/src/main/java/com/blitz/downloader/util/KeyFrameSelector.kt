package com.blitz.downloader.util

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.util.FaceFrameSelector.ScoredFrame
import com.blitz.downloader.util.ThresholdFrameSelector.Quality
import com.blitz.downloader.util.ThresholdFrameSelector.clear
import com.blitz.downloader.util.ThresholdFrameSelector.distance
import com.blitz.downloader.util.ThresholdFrameSelector.measure
import com.blitz.downloader.util.ThresholdFrameSelector.similar
import kotlin.math.abs

/** 只在一次抽取中保留小图，原尺寸逐张解码并释放。 */
internal object KeyFrameSelector {
    private const val FACE_LIMIT = 18
    private const val EXTRA_LIMIT = 8
    private const val SIDE = 320

    data class Sample(val ms: Long, val quality: Quality)
    private data class Candidate(val sample: Sample, val bitmap: Bitmap)

    fun times(duration: Long, alternate: Boolean = false): List<Long> {
        if (duration <= 0) return emptyList()
        val count = when {
            duration <= 10_000 -> 24
            duration <= 30_000 -> 36
            duration <= 60_000 -> 48
            else -> 60
        }
        return (1..count).map { duration * (2 * it - if (alternate) 1 else 0) / (2 * (count + 1)) }.distinct()
    }

    fun neighbors(duration: Long, samples: List<Sample>): List<Pair<Sample, Long>> {
        val typical = ThresholdFrameSelector.typical(samples.map { it.quality })
        val soft = samples.filterNot { it.quality.clear(typical) }
        val step = (duration / 62).coerceIn(50L, 220L)
        val slots = minOf(soft.size, EXTRA_LIMIT / 2)
        return List(slots) { soft[it * soft.size / slots] }.flatMap { source ->
            listOf(source.ms - step, source.ms + step).filter { it in 0 until duration }.map { source to it }
        }
    }

    private fun detail(q: Quality) = 0.55 * q.sharpness + 0.30 * q.center + 0.15 * q.texture

    /** 先按清晰度合并相似画面，再按时间分桶，限制人脸检测开销。 */
    fun shortlist(samples: List<Sample>, baseline: Double): List<Int> {
        val independent = mutableListOf<Int>()
        for (i in samples.indices.filter { samples[it].quality.clear(baseline) }
            .sortedByDescending { detail(samples[it].quality) }) {
            if (independent.none { similar(samples[i].quality, samples[it].quality) }) independent += i
        }
        val ordered = independent.sortedBy { samples[it].ms }
        if (ordered.size <= FACE_LIMIT) return ordered
        return List(FACE_LIMIT) { slot ->
            ordered.subList(slot * ordered.size / FACE_LIMIT, (slot + 1) * ordered.size / FACE_LIMIT)
                .maxBy { detail(samples[it].quality) }
        }
    }

    /** 对已合格的帧动态比较清晰度、主体、镜头差异和时间覆盖。门槛图优先常见场景。 */
    fun rank(samples: List<Sample>, faces: List<ScoredFrame>, duration: Long, threshold: Boolean): List<Int> {
        val face = faces.associateBy { it.index }
        val qualities = samples.map { it.quality }
        val baseline = ThresholdFrameSelector.typical(qualities)
        val pool = samples.indices.filter { i ->
            val f = face[i]
            qualities[i].clear(baseline) && !(f != null && f.score >= 0.08f && (f.detail ?: 10.0) < 1.25)
        }.toMutableList()
        if (threshold) return ThresholdFrameSelector.rank(qualities, faces.associate { it.index to it.score })
            .filter { it in pool }
        val best = pool.maxOfOrNull { detail(qualities[it]) } ?: return emptyList()
        val result = mutableListOf<Int>()
        while (pool.isNotEmpty()) {
            val wide = result.size == 1 && (face[result.first()]?.score ?: 0f) > 0.12f
            val options = if (wide) pool.filter { (face[it]?.score ?: 0f) <= 0.12f }.ifEmpty { pool } else pool
            val next = options.maxBy { i ->
                val q = qualities[i]
                val f = face[i]
                val subject = when {
                    f == null -> (q.center / 14).coerceAtMost(1.0) * 0.7
                    else -> ((f.detail ?: q.center) / 10).coerceAtMost(1.0) * if (f.score > 0.4f) 0.65 else 1.0
                }
                val novelty = result.minOfOrNull { distance(q, qualities[it]) / 42 }?.coerceAtMost(1.0) ?: 1.0
                val spread = result.minOfOrNull { abs(samples[i].ms - samples[it].ms) * 4.0 / duration }
                    ?.coerceAtMost(1.0) ?: 1.0
                // 两侧同景、中间突变时降低转场帧优先级，保留独立镜头的机会。
                val flash = i > 0 && i < qualities.lastIndex && distance(qualities[i-1], qualities[i+1]) < 20 &&
                    distance(q, qualities[i-1]) > 48 && distance(q, qualities[i+1]) > 48
                0.30 * detail(q) / best + 0.25 * subject + 0.15 * novelty +
                    0.10 * (q.contrast / 50).coerceAtMost(1.0) + 0.10 * (1 - q.clipped) +
                    0.10 * spread - (if (flash) 0.22 else 0.0)
            }
            result += next
            pool.remove(next)
        }
        return result
    }

    private fun preview(reader: MediaMetadataRetriever, ms: Long, width: Int, height: Int): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= 27) reader.getScaledFrameAtTime(
            ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST, width, height)
        else reader.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
            ?.let(VideoFrameExtractor::scaleAndRelease)
    }.getOrNull()

    fun extract(reader: MediaMetadataRetriever, duration: Long, limit: Int,
                threshold: Boolean = false, accept: (ImagePart) -> Boolean = { true },
                inspect: ((List<Quality>) -> Unit)? = null, stage: ((String) -> Unit)? = null,
                alternate: Boolean = false, check: () -> Unit = {}): VideoFrameExtraction {
        val candidates = mutableListOf<Candidate>()
        val visited = mutableSetOf<Long>()
        var decoded = 0
        var attempts = 0
        var duplicates = 0
        val width = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: SIDE
        val height = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: SIDE
        val ratio = minOf(1.0, SIDE.toDouble() / maxOf(width, height, 1))
        fun decode(ms: Long, near: Sample? = null) {
            check()
            if (!visited.add(ms)) return
            if (near != null) attempts++
            val bitmap = preview(reader, ms, (width * ratio).toInt().coerceAtLeast(1),
                (height * ratio).toInt().coerceAtLeast(1)) ?: return
            decoded++
            var kept = false
            try {
                val q = measure(bitmap)
                if (near != null && distance(near.quality, q) >= 40) return
                if (candidates.any { it.sample.quality.palette.contentEquals(q.palette) && it.bitmap.sameAs(bitmap) }) {
                    duplicates++
                    return
                }
                candidates += Candidate(Sample(ms, q), bitmap)
                kept = true
            } finally { if (!kept) bitmap.recycle() }
        }
        try {
            times(duration, alternate).forEach { decode(it) }
            for ((near, ms) in neighbors(duration, candidates.map { it.sample })) decode(ms, near)
            val all = candidates.map { it.sample }
            val qualities = all.map { it.quality }
            inspect?.invoke(qualities)
            val baseline = ThresholdFrameSelector.typical(qualities)
            val selected = shortlist(all, baseline).map { candidates[it] }
            duplicates += all.count { it.quality.clear(baseline) && selected.none { s -> s.sample === it } &&
                selected.any { s -> similar(it.quality, s.sample.quality) } }
            val chosen = selected.map { it.sample }
            stage?.invoke("人脸检测")
            val faces = FaceFrameSelector.selectFaceFrames(selected.map { it.bitmap }, FACE_LIMIT, check)
            candidates.forEach { it.bitmap.recycle() }
            candidates.clear()
            stage?.invoke("帧选择、缩放和压缩")
            val output = mutableListOf<ImagePart>()
            for (index in rank(chosen, faces, duration, threshold)) {
                check()
                val ms = chosen[index].ms
                val bytes = VideoFrameExtractor.frameAt(reader, ms) ?: continue
                val image = ImagePart(bytes, faces.any { it.index == index }, ms)
                if (!accept(image)) continue
                // 最终按用户配置重新解码、缩放和编码，必须再检查实际输出的细节。
                if (ThresholdFrameSelector.issues(bytes, qualities).any { it != FrameIssue.SCENE }) continue
                if (output.any { it.jpegBytes.contentEquals(bytes) }) continue
                output += image
                if (output.size >= limit) break
            }
            return VideoFrameExtraction(output, decoded, duplicates, attempts)
        } finally { candidates.forEach { it.bitmap.recycle() } }
    }
}
