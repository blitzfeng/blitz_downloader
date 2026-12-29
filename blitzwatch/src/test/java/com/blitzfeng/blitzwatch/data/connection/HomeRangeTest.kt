package com.blitzfeng.blitzwatch.data.connection

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

internal class HomeRangeTest : LocalSite() {
    private val root get() = Session(site.newBuilder().encodedPath("/").build(), 42, secret)
    private val path = "/Media/dir/clip.mp4"
    private val url get() = root.site.resolve("/d$path?sign=$secret")!!

    @Test fun discoveryIsReadOnlyAndSignedPathMustBeExact() = runBlocking {
        ok("""{"total":2,"content":[{"name":"media","is_dir":true},{"name":"other","is_dir":true}]}""")
        assertEquals(setOf(HomeSource.Media), api.homeSources(root))
        val list = server.takeRequest()
        assertEquals("/api/fs/list", list.path)
        assertEquals("""{"path":"/.blitz/indexes","page":1,"per_page":200,"refresh":false}""", list.body.readUtf8())
        for (bad in listOf("https://example.invalid/d$path?sign=x", "/p/elsewhere$path?sign=x",
            "/p$path", "/p$path?sign=x&sign=y", "/p/%2e%2e$path?sign=x")) {
            ok("""{"raw_url":"$bad","is_dir":false,"size":9}""")
            rejects(Problem.SIGNATURE) { api.homeLink(root, path, 9) }
        }
        ok("""{"raw_url":"$url","is_dir":false,"size":9}""")
        rejects(Problem.DAMAGED) { api.homeLink(root, path, 10) }
        ok("""{"raw_url":"$url","is_dir":false,"size":9}""")
        assertEquals(url, api.homeLink(root, path, 9))
    }

    @Test fun matchingPartialResponsesOnlyAndNoVersionMixing() {
        fun response() = MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 2-4/9")
            .setHeader("ETag", "\"a\"").setBody("234")
        val range = HomeRanges(9)
        server.enqueue(response())
        assertEquals("234", runBlocking { String(range.read(client, url, 2, 3)) })
        val get = server.takeRequest()
        assertEquals("bytes=2-4", get.getHeader("Range"))
        assertEquals("identity", get.getHeader("Accept-Encoding"))
        assertNull(get.getHeader("Authorization"))
        for (bad in listOf(
            response().setHeader("ETag", "\"b\""), response().setBody("23"),
            response().setChunkedBody("23", 2), response().setChunkedBody("2345", 2),
            response().setHeader("Content-Range", "bytes 2-4/10"),
            response().setHeader("Content-Range", "bytes 1-3/9"),
            response().addHeader("Content-Range", "bytes 2-4/9"),
            response().setHeader("Content-Encoding", "gzip"), response().setResponseCode(200),
        )) {
            server.enqueue(bad)
            rejects(Problem.DAMAGED) { range.read(client, url, 2, 3) }
        }
        server.enqueue(response().setResponseCode(403))
        rejects(Problem.SIGN_EXPIRED) { range.read(client, url, 2, 3) }
    }

    @Test fun twoBoundedLanesDeliverInOrderIncludingTail() = runBlocking {
        for (start in listOf(0L, 600_001L)) {
            val first = if (start == 0L) 262144 else 524288
            val end = start + first + BLOCK_SIZE * 3 + 7
            val outstanding = AtomicInteger()
            val consumed = mutableListOf<Int>()
            val secondFinished = CompletableDeferred<Unit>()
            val busy = AtomicInteger()
            var peak = 0
            withTimeout(3000) {
                prefetchHome(start, end, { bytes ->
                    consumed.add(bytes.first().toInt())
                    outstanding.addAndGet(-bytes.size)
                    delay(2)
                }) { offset, length ->
                    val n = if (offset == start) 0 else 1 + ((offset - start - first) / BLOCK_SIZE).toInt()
                    assertEquals(when (n) { 0 -> first; 4 -> 7; else -> BLOCK_SIZE }, length)
                    peak = maxOf(peak, busy.incrementAndGet())
                    assertTrue(outstanding.addAndGet(length) <= 2 * BLOCK_SIZE)
                    if (n == 1) secondFinished.await()
                    if (n == 2) secondFinished.complete(Unit)
                    busy.decrementAndGet()
                    ByteArray(length).apply { this[0] = n.toByte() }
                }
            }
            assertEquals(2, peak)
            assertEquals(listOf(0, 1, 2, 3, 4), consumed)
            assertEquals(0, outstanding.get())
        }
    }

    @Test fun cancellingBlockedRangesReleasesBothCallsAndUnblocksReader() = runBlocking {
        repeat(2) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) }
        val owner = Job()
        val ended = CompletableDeferred<Unit>()
        val stream = HomeStream(HomeLink(9) { _, _, _ ->
            try {
                coroutineScope {
                    launch { HomeRanges(9).read(client, url, 0, 3) }
                    launch { HomeRanges(9).read(client, url, 3, 3) }
                }
            } finally {
                ended.complete(Unit)
            }
        }, owner) {}
        stream.open(0, 9)
        val reading = async(Dispatchers.IO) { runCatching { stream.read(ByteArray(9), 0, 9) }.exceptionOrNull() }
        repeat(2) { assertNotNull(server.takeRequest(3, TimeUnit.SECONDS)) }
        stream.close()
        withTimeout(2000) {
            ended.await()
            assertTrue(reading.await() is StreamFailure)
        }
        owner.cancel()
    }

    @Test fun headerProbeDoesNotRequestBodyAndNextOpenStartsAtSeekPosition() {
        val owner = Job()
        val offsets = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val link = HomeLink(4L * BLOCK_SIZE) { start, end, deliver ->
            prefetchHome(start, end, deliver) { position, size ->
                offsets += position
                ByteArray(size) { (position % 127).toByte() }
            }
        }
        val byte = ByteArray(1)
        HomeStream(link, owner) {}.use { stream ->
            stream.open(0, -1)
            assertEquals(1, stream.read(byte, 0, 1))
            assertEquals(0, byte.first().toInt())
        }
        val start = 8_000_001L
        HomeStream(link, owner) {}.use { stream ->
            assertEquals(100L, stream.open(start, 100))
            assertEquals(1, stream.read(byte, 0, 1))
            assertEquals((start % 127).toInt(), byte.first().toInt())
            assertEquals(99, stream.read(ByteArray(100), 0, 100))
            assertEquals(-1, stream.read(byte, 0, 1))
        }
        owner.cancel()
        assertEquals(listOf(0L, start), offsets)
    }

    @Test fun malformedBlockIsNeverDelivered() {
        var delivered = false
        rejects(Problem.DAMAGED) {
            prefetchHome(0, 10, { delivered = true }) { _, _ -> ByteArray(9) }
        }
        assertFalse(delivered)
    }
}
