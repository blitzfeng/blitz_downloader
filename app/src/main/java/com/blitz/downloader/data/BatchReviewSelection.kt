package com.blitz.downloader.data

import android.content.Context
import android.util.AtomicFile
import com.blitz.downloader.model.sha256
import com.google.gson.Gson
import java.io.File
import java.io.FileNotFoundException

/** 长名单留在本机，Activity 重建和通知只传内容标识，避免全选时超出 Binder 限制。 */
internal object BatchReviewSelection {
    const val EXTRA = "batch_review_selection"
    private val keyPattern = Regex("selected-[0-9a-f]{64}")
    private val gson = Gson()

    @Synchronized
    fun save(context: Context, ids: List<String>): String {
        val selected = ids.distinct()
        require(selected.isNotEmpty())
        val key = "selected-" + sha256(gson.toJson(selected.sorted()))
        val file = AtomicFile(File(context.cacheDir, "batch-review/$key"))
        val output = file.startWrite()
        try {
            output.write(gson.toJson(selected).toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
        return key
    }

    @Synchronized
    fun read(context: Context, key: String): List<String>? {
        if (!keyPattern.matches(key)) return null
        return try {
            AtomicFile(File(context.cacheDir, "batch-review/$key")).openRead().bufferedReader().use {
                gson.fromJson(it, Array<String>::class.java).toList()
            }
        } catch (_: FileNotFoundException) {
            null
        }
    }
}
