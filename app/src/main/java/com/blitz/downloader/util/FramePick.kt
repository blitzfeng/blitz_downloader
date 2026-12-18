package com.blitz.downloader.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract.Document
import com.blitz.downloader.model.sha256
import java.io.File

internal data class FramePick(val ms: Long, val face: Boolean, val manual: Boolean = false) {
    companion object {
        /** 带门槛图时保留手选位置，保留下来的图片仍按预览顺序编号。 */
        fun limited(picks: List<FramePick>, limit: Int): List<FramePick> {
            val keep = picks.sortedByDescending { it.manual }.take(limit).toSet()
            return picks.filter { it in keep }
        }
    }
}

/** 每个作品只存一个已确认的时间列表。文件版本变化后旧设置无效。 */
internal class FramePickStore(private val context: Context, videoId: String) {
    private val prefs = context.getSharedPreferences("video-frame-picks", Context.MODE_PRIVATE)
    private val key = sha256(videoId)

    fun revision(uri: Uri): String? = runCatching {
        val (size, modified) = if (uri.scheme == "file") {
            val f = File(requireNotNull(uri.path))
            require(f.isFile && f.canRead())
            f.length() to f.lastModified()
        } else {
            context.contentResolver.query(uri, arrayOf(Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED),
                null, null, null)?.use { cursor ->
                require(cursor.moveToFirst())
                cursor.getLong(cursor.getColumnIndexOrThrow(Document.COLUMN_SIZE)) to
                    cursor.getLong(cursor.getColumnIndexOrThrow(Document.COLUMN_LAST_MODIFIED))
            } ?: return null
        }
        require(size > 0 && modified > 0)
        sha256("$uri:$size:$modified")
    }.getOrNull()

    fun load(uri: Uri): List<FramePick> {
        val value = prefs.getString(key, null) ?: return emptyList()
        val version = revision(uri) ?: return emptyList()
        if (value.substringBefore('|') != version) return emptyList()
        return runCatching {
            value.substringAfter('|').split(',').map {
                val (ms, face, manual) = it.split(':')
                FramePick(ms.toLong(), face.toBooleanStrict(), manual.toBooleanStrict())
            }.also(::validate)
        }.getOrDefault(emptyList())
    }

    private fun validate(picks: List<FramePick>) {
        require(picks.size in 1..8 && picks.all { it.ms >= 0 } && picks.distinctBy { it.ms }.size == picks.size)
    }

    fun save(uri: Uri, version: String, picks: List<FramePick>) {
        validate(picks)
        check(version == revision(uri)) { "原视频已变化，请重新选帧" }
        val value = picks.joinToString(",") { "${it.ms}:${it.face}:${it.manual}" }
        check(prefs.edit().putString(key, "$version|$value").commit()) { "无法保存，请检查存储空间" }
    }

    fun reset() {
        check(prefs.edit().remove(key).commit()) { "无法恢复自动选帧，请重试" }
    }
}
