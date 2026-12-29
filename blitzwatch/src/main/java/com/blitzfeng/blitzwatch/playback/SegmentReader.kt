package com.blitzfeng.blitzwatch.playback

import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.Asset
import kotlinx.coroutines.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal enum class ByteSource { MEDIA, PREFIX, CACHE }
internal fun interface Traffic {
    fun record(key: String, pass: Long, prefetch: Boolean, source: ByteSource, count: Int)
}

/** 同一准备周期共用签名和取消域。取址与媒体读取都在播放器加载线程或预取 IO 线程执行。 */
internal class Transfer(
    val cache: PlaybackCache,
    scope: LibraryScope,
    val asset: Asset,
    val floor: Long,
    val prefetch: Boolean = false,
    @Volatile var pass: Long = 1,
    private val traffic: Traffic? = null,
    private val online: () -> Boolean,
    private val authorized: () -> Boolean,
    private val onNetwork: () -> Unit = {},
    private val restricted: () -> Unit = {},
    private val resolve: suspend () -> StreamTarget,
) {
    val key = videoKey(scope, asset)
    val generation = cache.epoch
    private val job = Job()
    private val calls = AtomicReference<StreamCalls?>()
    private var writable = cache.limit > 0

    private var pinned = false
    @Volatile var complete = false
        private set

    @Synchronized fun pin() {
        checkActive()
        if (!prefetch && !pinned) {
            cache.pin(key)
            pinned = true
            complete = runCatching { cache.coverage(key, asset.size)?.complete == true }.getOrDefault(false)
        }
    }

    @Synchronized fun releasePin() {
        if (pinned) cache.unpin(key)
        pinned = false
    }

    fun cancel() {
        job.cancel()
        calls.getAndSet(null)?.cancel()
    }

    fun checkActive() {
        if (!job.isActive || !authorized() || (prefetch && generation != cache.epoch)) {
            throw StreamFailure(Problem.UNLOCK)
        }
    }

    fun hit(count: Int) { traffic?.record(key, pass, prefetch, ByteSource.CACHE, count) }

    fun stream(): MediaStream {
        checkActive()
        if (!online()) throw StreamFailure(Problem.NETWORK)
        val link = try {
            runBlocking(job) { resolve() }
        } catch (e: ConnectionFailure) {
            throw StreamFailure(e.problem)
        } catch (_: Exception) {
            throw StreamFailure(Problem.NETWORK)
        }
        if (link.size != asset.size) throw StreamFailure(Problem.DAMAGED)
        if (link is HomeLink) return HomeStream(link, job) { count ->
            onNetwork()
            traffic?.record(key, pass, prefetch, ByteSource.MEDIA, count)
        }
        val group = StreamCalls(link as VideoLink)
        calls.set(group)
        checkActive()
        if (!online()) throw StreamFailure(Problem.NETWORK)
        return group.stream { count, prefix ->
            onNetwork()
            traffic?.record(key, pass, prefetch, if (prefix) ByteSource.PREFIX else ByteSource.MEDIA, count)
        }
    }

    fun commit(start: Long, data: ByteArray, length: Int) {
        if (!writable || generation != cache.epoch || !job.isActive || !authorized()) return
        writable = runCatching { cache.write(key, asset.size, generation, floor, start, data, length) }.getOrDefault(false)
        if (writable && !prefetch && start + length == asset.size) {
            complete = runCatching { cache.coverage(key, asset.size)?.complete == true }.getOrDefault(false)
        }
        if (!writable) {
            restricted()
            if (prefetch) throw StreamFailure(Problem.DAMAGED)
        }
    }

    fun fill() {
        SegmentReader(this).use { reader ->
            reader.open(0, -1)
            if (!cache.reserveNext(key, asset.size, floor, generation)) return
            try {
                val buffer = ByteArray(64 * 1024)
                var bytes = 0L
                while (true) {
                    val count = reader.read(buffer, 0, buffer.size)
                    if (count < 0) break
                    bytes += count
                    checkActive()
                    // 下一条的首块先行，其余部分给手动任务让路。同键读者由区间锁交接。
                    while (bytes >= 256 * 1024 && cache.manualKeys.any { it != key } && key !in cache.manualKeys) {
                        checkActive()
                        Thread.sleep(50)
                    }
                }
            } finally {
                cache.releaseNext(key, generation)
            }
        }
    }
}

/** 按已提交区间切换来源。保持缺口的单个 HTTP 响应，每 256 KiB 提交，切片不等待整部视频。 */
internal class SegmentReader(private val task: Transfer) : AutoCloseable {
    private val gate = task.cache.gate(task.key)
    private val block = ByteArray(256 * 1024)
    private var locked = false
    private var position = 0L
    private var end = 0L
    private var upstream: MediaStream? = null
    private var gapEnd = 0L
    private var used = 0
    private var cursor = 0

    fun open(start: Long, length: Long): Long {
        if (start !in 0..task.asset.size || length < -1 || locked) throw StreamFailure(Problem.DAMAGED)
        position = start
        end = if (length == -1L) task.asset.size else start + minOf(task.asset.size - start, length)
        try {
            task.checkActive()
            while (!gate.tryAcquire(40, TimeUnit.MILLISECONDS)) {
                task.checkActive()
                task.cache.prioritize(task.key)
            }
            locked = true
            try {
                task.pin()
            } catch (e: Exception) {
                close()
                throw e
            }
        } catch (_: InterruptedException) {
            throw StreamFailure(Problem.NETWORK)
        }
        return end - start
    }

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        task.checkActive()
        if (length == 0) return 0
        if (position == end) return -1
        if (upstream == null && cursor == used) {
            cursor = 0
            used = 0
            val span = runCatching { task.cache.read(task.key, position, end, block) }.getOrDefault(position - end)
            if (span > 0) {
                used = span.toInt()
            } else {
                gapEnd = position - span
                val stream = task.stream()
                upstream = stream
                stream.open(position, -span)
            }
        }
        val stream = upstream
        val count = if (stream == null) {
            val n = minOf(length, used - cursor)
            block.copyInto(buffer, offset, cursor, cursor + n)
            cursor += n
            task.hit(n)
            n
        } else {
            val n = stream.read(buffer, offset, minOf(length, block.size - used))
            if (n <= 0) throw StreamFailure(Problem.NETWORK)
            task.checkActive()
            buffer.copyInto(block, used, offset, offset + n)
            used += n
            n
        }
        position += count
        if (stream != null) {
            if (used == block.size || position == gapEnd) flush()
            if (position == gapEnd) {
                stream.close()
                upstream = null
            }
        }
        return count
    }

    private fun flush() {
        val length = used
        used = 0
        if (length > 0) task.commit(position - length, block, length)
    }

    override fun close() {
        if (!locked) return
        try {
            upstream?.let {
                it.close()
                upstream = null
                flush()
            }
        } finally {
            used = 0
            cursor = 0
            locked = false
            gate.release()
        }
    }
}
