package com.blitz.downloader.data

import android.content.Context
import android.util.AtomicFile
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.model.sha256
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

internal data class FrameSelection(val key: String, val pinned: Long?, val excluded: Set<String>) {
    fun accepts(image: ImagePart): Boolean = excluded.isEmpty() ||
        ("ms:${image.estimatedMs}" !in excluded && image.jpegBytes.digest() !in excluded)
}

/** 本机按标签、作品、文件版本隔离手选时间和排除项。显式手选优先，恢复自动时继续排除。 */
internal class ThresholdFrameChoice(context: Context, tagId: Long, videoId: String, source: File) {
    private val preferences = context.getSharedPreferences("threshold-frame-times", Context.MODE_PRIVATE)
    private val fileVersion = sha256("${source.path}:${source.length()}:${source.lastModified()}")
    private val key = sha256("$tagId:$videoId:$fileVersion")

    val time: Long? get() = preferences.getLong(key, -1L).takeIf { it >= 0 }
    val selection: FrameSelection get() = synchronized(lock) {
        FrameSelection(key, time, preferences.getStringSet("excluded:$key", emptySet()).orEmpty().toSet())
    }

    fun select(ms: Long?) = synchronized(lock) {
        require(ms == null || ms >= 0)
        val editor = preferences.edit()
        if (ms == null) editor.remove(key) else editor.putLong(key, ms)
        editor.apply()
        ThresholdVideoCleanup.framesChanged()
    }

    fun cacheKey(ms: Long?) = sha256("scene-v4:${com.blitz.downloader.util.AiFrameImage.divisor}:$fileVersion:${ms ?: "auto"}")

    fun cache(root: File, state: FrameSelection): ThresholdFrameCache {
        val base = cacheKey(state.pinned)
        val name = if (state.pinned != null || state.excluded.isEmpty()) base
            else sha256("$base:$key:${state.excluded.sorted()}")
        return ThresholdFrameCache(File(root, "threshold-reference-frames/$name.frame"))
    }

    fun remove(root: File, expected: FrameSelection, images: List<ImagePart>): Boolean = synchronized(lock) {
        if (images.isEmpty() || expected != selection || images.any { it.estimatedMs == null }) return false
        if (expected.pinned != null && images.any { it.estimatedMs != expected.pinned }) return false
        val excluded = expected.excluded + images.flatMap { listOf("ms:${it.estimatedMs}", it.jpegBytes.digest()) }
        val editor = preferences.edit().putStringSet("excluded:$key", excluded.toSet())
        if (expected.pinned != null) editor.remove(key)
        check(editor.commit()) { "无法持久保存排除记录，请检查存储空间并重新检查" }
        cache(root, expected).removeMatching(images)
        ThresholdVideoCleanup.framesChanged()
        true
    }

    private companion object { val lock = Any() }
}

/** 检查与分析共用同一缓存格式。只清除内容匹配的可再生缓存，绝不进入原视频或优选目录。 */
internal class ThresholdFrameCache(file: File) {
    private val cached = AtomicFile(file)

    fun read(): ImagePart? = synchronized(lock) {
        if (cached.baseFile.length() !in 11L..4_194_304L) return null
        val bytes = try { cached.readFully() } catch (_: IOException) { return null }
        if (bytes.size <= 10 || bytes[8] != 0xff.toByte() || bytes[9] != 0xd8.toByte()) return null
        ImagePart(bytes.copyOfRange(8, bytes.size), false, ByteBuffer.wrap(bytes).long)
    }

    fun write(image: ImagePart) = synchronized(lock) {
        val time = image.estimatedMs ?: return@synchronized
        try {
            val output = cached.startWrite()
            try {
                output.write(ByteBuffer.allocate(8).putLong(time).array())
                output.write(image.jpegBytes)
                cached.finishWrite(output)
            } catch (error: IOException) {
                cached.failWrite(output)
                throw error
            }
        } catch (_: IOException) {
            // 写缓存失败仍可以使用本次提取的画面。
        }
    }

    fun removeMatching(images: List<ImagePart>) = synchronized(lock) {
        val old = read() ?: return@synchronized
        if (images.any { it.jpegBytes.contentEquals(old.jpegBytes) }) cached.delete()
    }

    private companion object { val lock = Any() }
}
