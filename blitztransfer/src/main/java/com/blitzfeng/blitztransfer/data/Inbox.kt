package com.blitzfeng.blitztransfer.data

import com.blitzfeng.blitztransfer.net.Header
import java.io.File
import java.io.IOException
import java.io.OutputStream

private val forbidden = Regex("""[\p{Cc}\p{Cf}\\/:*?"<>|]""")

fun safeName(raw: String): String {
    val clean = raw.replace(forbidden, "_").trim { it.isWhitespace() || it == '.' }.ifBlank { "文件" }
    // 保留后缀，为重名编号预留空间，限制 UTF-8 路径长度。
    val suffix = clean.substringAfterLast('.', "").takeIf { it.length in 1..16 }?.let { ".$it" }.orEmpty()
    var base = clean.removeSuffix(suffix).take(190)
    while (base.toByteArray().size > 180) base = base.dropLast(1)
    return base.trimEnd { it.isHighSurrogate() } + suffix
}

class InsufficientSpace : IOException()

internal fun writeChecked(
    header: Header, availableSpace: Long, stream: OutputStream, write: (OutputStream) -> Unit
) {
    val limit = availableSpace - 16L * 1024 * 1024
    if (header.size > limit) throw InsufficientSpace()
    var count = 0L
    write(object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > limit - count) throw InsufficientSpace()
            stream.write(b, off, len)
            count += len
        }
    })
    check(header.size == -1L || count == header.size)
}

/** Android 7–9 使用同一卷的暂存目录，完成后再改名。 */
class Inbox(private val directory: File) {
    private val staging = File(directory, ".incoming")

    fun cleanup() {
        staging.listFiles()?.filter { it.isFile && it.name.startsWith("transfer") && it.extension == "part" }?.forEach { it.delete() }
    }

    fun files(): List<File> = directory.listFiles().orEmpty().filter { it.isFile }.sortedByDescending { it.lastModified() }

    fun save(header: Header, write: (OutputStream) -> Unit): File {
        check(staging.isDirectory || staging.mkdirs())
        check(directory.isDirectory || directory.mkdirs())
        val part = File.createTempFile("transfer", ".part", staging)
        try {
            part.outputStream().use { writeChecked(header, staging.usableSpace, it, write) }
            return publish(part, safeName(header.name))
        } finally {
            part.delete()
        }
    }

    @Synchronized private fun publish(part: File, name: String): File {
        val extension = name.substringAfterLast('.', "")
        val suffix = if (extension.isEmpty() || extension.length > 16) "" else ".$extension"
        val base = name.removeSuffix(suffix)
        var target = File(directory, name)
        var index = 1
        while (target.exists()) target = File(directory, "$base (${index++})$suffix")
        check(part.renameTo(target))
        return target
    }
}
