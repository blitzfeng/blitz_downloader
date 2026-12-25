package com.blitzfeng.blitzwatch.playback

import com.blitzfeng.blitzwatch.data.library.*
import java.io.File
import java.io.IOException
import okio.ByteString.Companion.encodeUtf8

/** 每个代次独立命名。同卷改名后，数据库提交前崩溃只会留下未引用文件。 */
internal class OfflineFiles(private val root: File) {
    private val readers = mutableMapOf<File, Int>()
    private val retired = mutableSetOf<File>()
    private fun directory(id: String) = File(root, id.encodeUtf8().sha256().hex())
    fun part(task: DownloadTask) = File(directory(task.asset.localId), "${task.token}.part")
    fun media(file: OfflineFile) = File(directory(file.asset.localId), "${file.token}.mp4")

    fun stage(task: DownloadTask, file: OfflineFile) {
        val source = part(task)
        if (!source.verified(task.asset)) throw Corrupt()
        if (!source.renameTo(media(file))) throw IOException()
    }

    @Synchronized fun retain(file: File): Boolean {
        if (!file.isFile || file in retired) return false
        readers[file] = (readers[file] ?: 0) + 1
        return true
    }

    @Synchronized fun release(file: File) {
        val count = readers[file] ?: return
        if (count > 1) readers[file] = count - 1 else {
            readers.remove(file)
            if (retired.remove(file)) file.delete()
        }
    }

    @Synchronized fun sweep(id: String, live: Set<File>) {
        directory(id).listFiles()?.filter { it !in live }?.forEach {
            if (it in readers) retired += it else it.delete()
        }
    }

    @Synchronized fun pending() = retired.sumOf { it.length() }
    @Synchronized fun usage(): OfflineUsage {
        var complete = 0L
        var partial = 0L
        root.walkTopDown().onFail { _, error -> throw error }.filter { it.isFile }.forEach {
            if (it.extension == "part") partial += it.length() else complete += it.length()
        }
        return OfflineUsage(complete, partial, pending())
    }

    fun used() = usage().let { it.complete + it.partial }
}

internal data class OfflineUsage(val complete: Long, val partial: Long, val pending: Long)
