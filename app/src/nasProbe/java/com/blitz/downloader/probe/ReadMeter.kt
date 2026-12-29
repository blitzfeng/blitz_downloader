package com.blitz.downloader.probe

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*

internal data class SpeedPlan(
    val seconds: Int = 60, val mib: Int = 256, val lanes: Int = 2,
    val kib: Int = 1024, val compare: Boolean = true
) {
    companion object {
        val times = listOf(15,30,60,120)
        val limits = listOf(96,256,512,1024)
        val levels = listOf(1,2,4,8)
        val sizes = listOf(512,1024,2048,4096)
    }
    init {
        require(seconds in times && mib in limits && lanes in levels && kib in sizes)
    }
    fun groups(mode: Mode) = if (compare && mode == Mode.NAS) levels else listOf(lanes)
}

internal data class Slice(val offset: Long,val length: Int)

// 请求发出前统一预留，最后一个分段按文件尾或预算余量截断。
internal class ReadBudget(private val size: Long, private val chunk: Int, private var left: Long) {
    private var offset = 0L
    init { require(size > 0 && chunk in 1..4194304 && left > 0) }

    @Synchronized fun claim(): Slice? {
        if (left == 0L) return null
        val count = minOf(size-offset,chunk.toLong(),left)
        val slice = Slice(offset,count.toInt())
        offset = (offset+count) % size
        left -= count
        return slice
    }
}

internal data class RatePoint(val ms: Long,val rate: Double)

internal class ReadMeter(val start: Long, val limit: Long, val duration: Long) {
    private val incoming = AtomicLong()
    private var lastSample = start
    private var lastBytes = 0L
    private val points = mutableListOf<RatePoint>()
    var bytes = 0L
        private set
    private var end = start
    private var slowest = 0L
    private var count = 0
    private var overlap = 0L
    val elapsed get() = end - start
    val mbps get() = bytes * 0.008 / elapsed.coerceAtLeast(1)

    fun progress(n: Int) { incoming.addAndGet(n.toLong()) }
    @Synchronized fun record(n: Int, before: Long, after: Long, duringAi: Boolean = false) {
        require(n > 0 && n <= limit - bytes && before >= start && after >= before)
        end = maxOf(end,after)
        bytes += n
        count++
        slowest = maxOf(slowest, after-before)
        if (duringAi) overlap += n
    }

    @Synchronized fun overlapping() = overlap

    // 曲线基于已到达的正文，避免 4 MiB 分段在校验结束时形成虚假瞬时尖峰。
    fun sample(now: Long): List<RatePoint> {
        val dt = now-lastSample
        if (dt >= 1000) {
            val total = incoming.get()
            points += RatePoint(now-start,(total-lastBytes)*0.008/dt)
            lastSample = now
            lastBytes = total
        }
        return points.toList()
    }

    @Synchronized fun summary() = "%.2f MiB / %.2f 秒 · 平均 %.2f Mbps (%.2f MiB/s)".format(
        bytes / 1048576.0,elapsed / 1000.0,mbps,mbps / 8.388608)

    @Synchronized fun detail(): String {
        val speeds = points.map { it.rate }
        val rates = if (speeds.isEmpty()) "不足 1 秒" else
            "最新 %.2f · 最低 %.2f · 峰值 %.2f Mbps".format(speeds.last(),speeds.min(),speeds.max())
        return "$rates · ${count} 段 · 最慢 ${slowest} ms"
    }
}

// 各工作协程完成一段即独立补充，避免等待同批最慢请求。
internal suspend fun pumpReads(
    workers: Int, size: Long, chunk: Int, meter: ReadMeter, now: () -> Long,
    read: (Slice) -> Int, overlap: (Long,Long) -> Boolean,
    sample: () -> Unit, abort: () -> Unit
) = coroutineScope {
    val budget = ReadBudget(size,chunk,meter.limit)
    val jobs = List(workers) {
        async(Dispatchers.IO) {
            try {
                while (isActive) {
                    val before = now()
                    if (before - meter.start >= meter.duration) break
                    val slice = budget.claim() ?: break
                    val n = read(slice)
                    check(n == slice.length)
                    val after = now()
                    meter.record(n,before,after,overlap(before,after))
                }
            } catch (e: Throwable) {
                abort()
                throw e
            }
        }
    }
    try {
        while (withTimeoutOrNull(1000L) { jobs.awaitAll() } == null) sample()
        sample()
    } catch (e: Throwable) {
        abort()
        throw e
    }
}
