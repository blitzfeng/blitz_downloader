@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.blitzfeng.blitzwatch.playback

import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import com.blitzfeng.blitzwatch.data.connection.LibraryScope
import com.blitzfeng.blitzwatch.data.connection.homeSource
import com.blitzfeng.blitzwatch.data.connection.shortLibraryId
import com.blitzfeng.blitzwatch.data.library.Asset
import okio.ByteString.Companion.encodeUtf8
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Semaphore

internal const val MB = 1024L * 1024
internal const val GB = 1024 * MB

internal enum class CacheLimit(val label: String, val bytes: Long) {
    OFF("关闭", 0), SMALL("256 MB", 256 * MB), MEDIUM("512 MB", 512 * MB),
    ONE("1 GB", GB), TWO("2 GB", 2 * GB), THREE("3 GB", 3 * GB), FIVE("5 GB", 5 * GB),
}

internal fun reserve(car: Boolean) = if (car) 10 * GB else 5 * GB

internal fun videoKey(scope: LibraryScope, asset: Asset): String {
    require(asset.role == "video" && asset.size > 0)
    val identity = listOf(scope.site, scope.accountId, scope.libraryId, asset.role, asset.sha256, asset.size)
    val partition = if (scope.homeSource == null && scope.shortLibraryId == null) identity else identity + asset.videoId
    return partition.joinToString("\u0000").encodeUtf8().sha256().hex()
}

internal data class Space(val used: Long?, val pending: Long, val available: Long?, val limit: Long)
internal data class Reclaimed(val released: Long, val pending: Long)

internal data class Coverage(val ranges: List<LongRange>, val size: Long) {
    val bytes get() = ranges.sumOf { it.last - it.first + 1 }
    val complete get() = ranges.singleOrNull() == 0L until size
}

// 由 SimpleCache 维护跨重开的触碰时间。实际淘汰须同时考虑播放器占用和空间承诺。
private class TouchPolicy : CacheEvictor {
    override fun requiresCacheSpanTouches() = true
    override fun onCacheInitialized() = Unit
    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) = Unit
    override fun onSpanAdded(cache: Cache, span: CacheSpan) = Unit
    override fun onSpanRemoved(cache: Cache, span: CacheSpan) = Unit
    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) = Unit
}

/** 只在 IO 线程访问磁盘。网络等待不占用索引锁，只有同一键的流需要交接。 */
internal class PlaybackCache(
    context: Context,
    private val directory: File = File(context.cacheDir, "watch-video"),
    // 只计算当前可写空间，不将系统可能回收的其他应用缓存算入预留。
    private val available: () -> Long = { android.os.StatFs(context.cacheDir.path).availableBytes },
    initialLimit: Long = CacheLimit.THREE.bytes,
) {
    companion object {
        private var shared: PlaybackCache? = null
        @Synchronized fun get(context: Context) =
            shared ?: PlaybackCache(context.applicationContext).also { shared = it }
    }

    val carDevice = context.resources.configuration.let {
        carStorage(it.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK ==
            android.content.res.Configuration.UI_MODE_TYPE_CAR, it.smallestScreenWidthDp)
    }
    @Volatile var blocked = false
    @Volatile var manualKeys: Set<String> = emptySet()
    @Synchronized fun downloadPressure() = DownloadPressure(blocked, committed.isNotEmpty())

    // 播放与定位可中断同键的慢响应，不需要等到下一次 256 KiB 提交。
    private val downloads = mutableMapOf<String, () -> Unit>()

    @Synchronized fun beginDownload(key: String, yield: () -> Unit) { downloads[key] = yield }
    @Synchronized fun endDownload(key: String) { downloads.remove(key) }
    fun prioritize(key: String) { synchronized(this) { downloads[key] }?.invoke() }

    // 摘要不符时，当前下载持有同版门锁。释放后再读不能继续命中同一批坏数据。
    @Synchronized fun discardCorrupt(key: String) {
        val cache = disk ?: return
        cache.getCachedSpans(key).forEach { span ->
            deferred += span.id
        }
    }

    private val offline = OfflineBudget(carDevice)

    @Synchronized fun adjustQuota(bytes: Long, used: () -> Long) = offline.adjust(bytes, used())
    @Synchronized fun offlineLimit() = offline.limit
    @Synchronized fun promised() = offline.pending

    @Synchronized fun reserveDownload(token: String, missing: Long, used: () -> Long) =
        offline.acquire(token, missing, used(), available() - committed.values.sum())

    @Synchronized fun writeDownload(token: String, count: Int, action: () -> Unit) =
        offline.write(token, count, available() - committed.values.sum(), action)

    @Synchronized fun releaseDownload(token: String) = offline.release(token)

    private val database = StandaloneDatabaseProvider(context.applicationContext)
    private val disk by lazy {
        runCatching {
            SimpleCache(directory, TouchPolicy(), database).also {
                try {
                    it.checkInitialization()
                } catch (e: Exception) {
                    it.release()
                    throw e
                }
            }
        }.getOrNull()
    }
    private val readers = mutableMapOf<String, Int>()
    private val deferred = mutableSetOf<Pair<String, Long>>()
    private val gates = mutableMapOf<String, Semaphore>()
    private val committed = mutableMapOf<String, Long>()
    @Volatile var epoch = 0L
        private set
    @Volatile var limit = initialLimit
        private set

    @Synchronized fun gate(key: String) = gates.getOrPut(key) { Semaphore(1, true) }

    @Synchronized fun pin(key: String) {
        readers[key] = (readers[key] ?: 0) + 1
    }

    @Synchronized fun unpin(key: String) {
        val count = readers[key] ?: return
        if (count > 1) {
            readers[key] = count - 1
            return
        }
        readers.remove(key)
        if (deferred.any { it.first == key }) {
            disk?.let { cache ->
                cache.getCachedSpans(key).filter { it.id in deferred }.forEach(cache::removeSpan)
            }
            deferred.removeAll { it.first == key }
        }
    }

    private val CacheSpan.id get() = key to position
    private fun Cache.spans() = keys.flatMap { getCachedSpans(it) }
    private fun Cache.pending() = if (deferred.isEmpty()) 0L else spans().filter { it.id in deferred }.sumOf { it.length }

    @Synchronized fun space() = runCatching {
        Space(disk?.cacheSpace, disk?.pending() ?: 0, runCatching { available() }.getOrNull(), limit)
    }.getOrElse { Space(null, 0, null, limit) }

    @Synchronized fun metadataIsPrivate(): Boolean {
        val cache = disk ?: return false
        return cache.keys.all { key ->
            key.matches(Regex("[0-9a-f]{64}")) &&
                androidx.media3.datasource.cache.ContentMetadata.getRedirectedUri(cache.getContentMetadata(key)) == null
        }
    }

    @Synchronized fun coverage(key: String, size: Long): Coverage? {
        val cache = disk ?: return null
        val ranges = mutableListOf<LongRange>()
        for (span in cache.getCachedSpans(key)) {
            val file = span.file
            if (file == null || !file.canRead() || file.length() != span.length) {
                cache.removeSpan(span)
                deferred.remove(span.id)
                continue
            }
            if (span.id in deferred) continue
            val previous = ranges.lastOrNull()
            val begin = if (previous != null && previous.last + 1 == span.position) {
                ranges.removeAt(ranges.lastIndex).first
            } else span.position
            ranges += begin until span.position + span.length
        }
        return Coverage(ranges, size)
    }

    private fun Cache.trim(target: Long, defer: Boolean, protect: String? = null) {
        if (cacheSpace <= target) return
        var remaining = cacheSpace - pending()
        val order = spans().sortedWith(compareBy({ it.key in readers }, { it.lastTouchTimestamp }))
        for (span in order) {
            if (remaining <= target) break
            if (span.key == protect || span.key in committed || span.id in deferred) continue
            if (span.key in readers) {
                if (!defer) continue
                deferred += span.id
            } else removeSpan(span)
            remaining -= span.length
        }
    }

    @Synchronized fun adjust(newLimit: Long = limit, clear: Boolean = false): Reclaimed {
        require(newLimit >= 0)
        val cache = disk
        if (newLimit < limit || clear) {
            epoch++
            committed.clear()
        }
        limit = newLimit
        checkNotNull(cache)
        val before = cache.cacheSpace
        cache.trim(if (clear) 0 else limit, true)
        return Reclaimed(before - cache.cacheSpace, cache.pending())
    }

    @Synchronized fun reserveNext(key: String, size: Long, floor: Long, generation: Long): Boolean {
        val cache = disk ?: return false
        if (generation != epoch || size > limit || key in readers || key in committed) return false
        val missing = size - (coverage(key, size)?.bytes ?: 0)
        if (missing <= 0 || missing > available() - floor - offline.pending - committed.values.sum()) return false
        val target = limit - missing - committed.values.sum()
        cache.trim(target, false, key)
        if (cache.cacheSpace > target) return false
        committed[key] = missing
        return true
    }

    @Synchronized fun releaseNext(key: String, generation: Long) {
        if (generation == epoch) committed.remove(key)
    }

    // 返回负值表示缺口长度。对真实文件二次核对，系统回收后立即降级。
    @Synchronized fun read(key: String, start: Long, end: Long, buffer: ByteArray): Long {
        val cache = disk ?: return start - end
        val length = cache.getCachedLength(key, start, end - start)
        if (length < 0) return length
        val span = cache.startReadWriteNonBlocking(key, start, length) ?: return start - end
        if (!span.isCached) {
            cache.releaseHoleSpan(span)
            return start - end
        }
        return try {
            val count = minOf(span.position + span.length - start, end - start, buffer.size.toLong())
            RandomAccessFile(requireNotNull(span.file), "r").use {
                check(it.length() == span.length)
                it.seek(start - span.position)
                it.readFully(buffer, 0, count.toInt())
            }
            count
        } catch (_: Exception) {
            cache.removeSpan(span)
            deferred.remove(span.id)
            -minOf(span.position + span.length - start, end - start)
        }
    }

    // 仅承诺预取尚未落盘的部分。前台短块在索引锁内同步写完，不重复扣除已写字节。
    @Synchronized fun write(
        key: String, size: Long, generation: Long, floor: Long, start: Long, bytes: ByteArray, count: Int,
    ): Boolean {
        val cache = disk ?: return false
        if (generation != epoch || size > limit || count <= 0) return false
        val other = committed.values.sum() - (committed[key] ?: 0)
        if (available() - floor - offline.pending - other < count) return false
        val target = limit - count - other
        cache.trim(target, false, key)
        if (cache.cacheSpace > target) return false
        val hole = cache.startReadWriteNonBlocking(key, start, count.toLong()) ?: return false
        if (hole.isCached) return false
        try {
            val file = cache.startFile(key, start, count.toLong())
            try {
                file.outputStream().use { it.write(bytes, 0, count) }
                cache.commitFile(file, count.toLong())
                committed[key]?.let { committed[key] = (it - count).coerceAtLeast(0) }
                return true
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        } finally {
            cache.releaseHoleSpan(hole)
        }
    }

    @Synchronized fun release() {
        disk?.release()
        database.close()
    }
}
