package com.blitzfeng.blitzwatch

import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.playback.*
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal class SegmentCacheTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(app.cacheDir, "p4-segment-${UUID.randomUUID()}")
    private var free = 12 * GB
    private var cache = PlaybackCache(app, dir, { free })
    private val site = PlaybackSite(sizes = listOf(1024 * 1024))
    private val revision = HomeRevision(site.scope, "demo", 1, "v1", "test", 1)
    private val digest = site.movies.first()
    private val asset = Asset("demo", "00", "video",
        "media/${digest.sha256.take(2)}/${digest.sha256}-0.mp4", digest.sha256, digest.size)
    private val key = videoKey(site.scope, asset)
    private var authorized = true
    private var online = true
    private var limited = false
    private val media = AtomicLong()
    private val prefix = AtomicLong()
    private fun task(next: Boolean = false, car: Boolean = false) = Transfer(
        cache, site.scope, asset, reserve(car), next, traffic = Traffic { _, _, _, source, n ->
            when (source) {
                ByteSource.MEDIA -> media.addAndGet(n.toLong())
                ByteSource.PREFIX -> prefix.addAndGet(n.toLong())
                else -> Unit
            }
        }, online = { online }, authorized = { authorized }, restricted = { limited = true },
    ) { site.cloud.video(revision, asset) }

    private fun read(start: Int, length: Int, car: Boolean = false) {
        val transfer = task(car = car)
        try {
            SegmentReader(transfer).use {
                val out = ByteArray(length)
                assertEquals(length.toLong(), it.open(start.toLong(), length.toLong()))
                var pos = 0
                while (pos < length) pos += it.read(out, pos, length - pos)
                assertArrayEquals(site.clips.first().copyOfRange(start, start + length), out)
            }
        } finally {
            transfer.cancel()
            transfer.releasePin()
        }
    }

    private fun coverage() = cache.coverage(key, MB)!!

    @After fun close() {
        cache.release()
        site.close()
    }

    @Test fun seekHolesReopenAndAuthorization() {
        assertSame(PlaybackCache.get(app), PlaybackCache.get(app))
        read(0, 4000)
        read(9000, 2000)
        assertEquals(listOf(0L..3999, 9000L..10999), coverage().ranges)
        read(2000, 10000)
        assertEquals(listOf(0, 9000, 4000, 11000), site.offsets.toList())
        assertEquals(12000L, media.get())
        site.ignoreRange = true
        read(12000, 1000)
        assertEquals(12000L, prefix.get())
        site.ignoreRange = false
        read(0, MB.toInt())
        assertEquals(MB, media.get())
        assertTrue(coverage().complete)
        assertTrue(cache.metadataIsPrivate())
        val count = site.paths.size
        cache.release()
        cache = PlaybackCache(app, dir)
        online = false
        read(0, MB.toInt())
        assertEquals(count, site.paths.size)
        assertTrue(coverage().complete)
        assertEquals(0L, cache.coverage(videoKey(site.scope.copy(accountId = 9), asset), MB)!!.bytes)
        assertEquals(0L, cache.coverage(videoKey(site.scope, asset.copy(sha256 = "other")), MB)!!.bytes)
        authorized = false
        assertThrows(StreamFailure::class.java) { read(0, 1) }
        android.util.Log.i("WatchP4", "拖动 206+200 media=$media prefix=$prefix offsets=${site.offsets} 区间=${coverage().ranges}")
    }

    @Test fun badRangesTruncationAndReclaimedFile() {
        site.wrongRange = true
        assertThrows(StreamFailure::class.java) { read(2000, 1000) }
        assertEquals(0L, coverage().bytes)
        site.wrongRange = false
        site.truncate = true
        assertThrows(StreamFailure::class.java) { read(0, MB.toInt()) }
        assertFalse(coverage().complete)
        site.truncate = false
        read(0, MB.toInt())
        assertTrue(coverage().complete)
        check(dir.walkTopDown().first { it.name.endsWith(".exo") }.delete())
        assertFalse(coverage().complete)
        read(0, MB.toInt())
        assertTrue(coverage().complete)
    }

    @Test fun continuousPrefixThenOfflineHoleAndWriteFailure() {
        read(0, 1000)
        val requests = site.paths.size
        online = false
        val current = task()
        SegmentReader(current).use {
            it.open(0, -1)
            assertEquals(1000, it.read(ByteArray(2000), 0, 2000))
            assertEquals(Problem.NETWORK, assertThrows(StreamFailure::class.java) {
                it.read(ByteArray(2000), 0, 2000)
            }.problem)
        }
        current.releasePin()
        assertEquals(requests, site.paths.size)
        cache.release()
        online = true
        cache = PlaybackCache(app, dir, { throw java.io.IOException("模拟磁盘故障") })
        read(1000, 1000)
        assertTrue(limited)
        assertEquals(1000L, coverage().bytes)
    }

    @Test fun quotaBoundariesAndDeferredEviction() {
        for (car in listOf(true, false)) {
            free = reserve(car) + MB - 1
            val before = site.paths.size
            task(true, car).fill()
            assertEquals(before, site.paths.size)
            free = reserve(car)
            read(0, 4000, car)
            assertTrue(limited)
            assertEquals(0L, coverage().bytes)
            free += MB
            task(true, car).fill()
            assertTrue(coverage().complete)
            assertEquals(MB, cache.adjust(clear = true).released)
        }
        free = 12 * GB
        cache.adjust(MB - 1)
        read(0, 50)
        assertEquals(0L, coverage().bytes)
        cache.adjust(0)
        read(0, 100)
        assertEquals(0L, cache.space().used)
        cache.adjust(2000)
        fun add(key: String) = cache.write(key, 1000, cache.epoch, 0, 0, ByteArray(1000), 1000)
        assertTrue(add("first"))
        Thread.sleep(25)
        assertTrue(add("second"))
        Thread.sleep(25)
        cache.read("first", 0, 1000, ByteArray(1000))
        assertTrue(add("third"))
        assertEquals(0L, cache.coverage("second", 1000)!!.bytes)
        cache.pin("first")
        val old = cache.epoch
        assertEquals(Reclaimed(1000, 1000), cache.adjust(0))
        assertFalse(cache.write("third", 1000, old, 0, 0, ByteArray(1000), 1000))
        cache.unpin("first")
        assertEquals(0L, cache.space().used)
        assertEquals(0L, cache.space().pending)
    }

    @Test fun cancelDuringBlockedResponseReleasesGate() = runBlocking {
        site.slow = 0
        val next = task(true)
        val worker = async(Dispatchers.IO) { runCatching { next.fill() } }
        withTimeout(4000) { while (coverage().bytes == 0L) delay(20) }
        val old = cache.epoch
        val released = cache.adjust(clear = true)
        next.cancel()
        withTimeout(1000) { worker.await() }
        assertTrue(cache.gate(key).tryAcquire(1, TimeUnit.SECONDS))
        cache.gate(key).release()
        assertTrue(released.released > 0)
        assertTrue(cache.epoch != old)
        assertEquals(0L, cache.space().used)
        site.slow = -1
        read(0, 1000)
    }
}
