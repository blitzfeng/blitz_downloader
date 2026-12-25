package com.blitzfeng.blitzwatch.playback

import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.Asset
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import okio.ByteString.Companion.toByteString

internal fun carStorage(carMode: Boolean, smallestWidthDp: Int) = carMode || smallestWidthDp >= 600
internal fun parseQuota(text: String): Long? = text.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
    ?.toLongOrNull()?.takeIf { it in 1..Long.MAX_VALUE / GB }?.times(GB)

internal fun quota(car: Boolean) = if (car) 30 * GB else 10 * GB

/** 与预取共用 PlaybackCache 的监视器。磁盘已写量包含旧版、延迟删除和暂停的部分。 */
internal class OfflineBudget(private val car: Boolean) {
    private val reservations = mutableMapOf<String, Long>()
    var limit = quota(car)
        private set

    fun adjust(bytes: Long, used: Long) {
        require(bytes > 0)
        limit = bytes
        // 优先保留先到的承诺。被撤销的写入下次提交时进入空间不足，保留断点。
        var left = bytes - used
        reservations.entries.removeAll { entry ->
            if (entry.value > left) true else {
                left -= entry.value
                false
            }
        }
    }

    val pending get() = reservations.values.sum()

    fun acquire(token: String, missing: Long, used: Long, freeAfterPrefetch: Long): Boolean {
        if (token in reservations || missing < 0 || missing > limit - used - pending ||
            missing > freeAfterPrefetch - reserve(car) - pending) return false
        reservations[token] = missing
        return true
    }

    fun write(token: String, count: Int, freeAfterPrefetch: Long, action: () -> Unit) {
        val remaining = reservations[token] ?: throw NoSpace()
        if (count > remaining || freeAfterPrefetch - reserve(car) < pending) throw NoSpace()
        action()
        reservations[token] = remaining - count
    }

    fun release(token: String) { reservations.remove(token) }
}

internal class NoSpace : IOException()
internal class Corrupt : IOException()
internal class YieldDownload : IOException()

internal fun File.verified(asset: Asset, check: () -> Unit = {}): Boolean {
    if (!isFile || !canRead() || length() != asset.size) return false
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            check()
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().toByteString().hex().equals(asset.sha256, ignoreCase = true)
}

/** 调用者持有同版缓存读锁。每次写入后才前移断点，HTTP 200 由 VideoStream 从头核长并跳过前缀。 */
internal suspend fun copyGaps(
    size: Long, start: Long,
    read: (Long, ByteArray) -> Long,
    stream: suspend () -> VideoStream,
    check: () -> Unit,
    append: suspend (Long, ByteArray, Int, Boolean) -> Unit,
) {
    val buffer = ByteArray(256 * 1024)
    var offset = start
    var refreshed = false
    while (offset < size) {
        check()
        val span = read(offset, buffer)
        if (span > 0) {
            append(offset, buffer, span.toInt(), false)
            offset += span
            continue
        }
        require(span < 0 && span >= offset - size)
        val end = offset - span
        try {
            stream().use { source ->
                source.open(offset, -span)
                while (offset < end) {
                    check()
                    var used = 0
                    val count = minOf(buffer.size.toLong(), end - offset).toInt()
                    while (used < count) {
                        val n = source.read(buffer, used, count - used)
                        if (n <= 0) throw StreamFailure(Problem.NETWORK)
                        used += n
                    }
                    append(offset, buffer, count, true)
                    offset += count
                }
            }
        } catch (e: StreamFailure) {
            if (e.problem != Problem.SIGN_EXPIRED || refreshed) throw e
            refreshed = true
        }
    }
}

internal fun File.resumeOffset(recorded: Long, size: Long): Long {
    val safe = minOf(recorded.coerceIn(0, size), length())
    if (length() != safe) RandomAccessFile(this, "rw").use { it.setLength(safe) }
    return safe
}
