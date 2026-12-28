package com.blitzfeng.blitzwatch.playback

import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

internal class OfflineTrafficTest : LocalSite() {
    private val body = "abcdefghijklmnop"
    private var bytes = 0
    private val asset = Asset("demo", "001", "video", "film.mp4", "digest", 16)
    // 显式匹配测试证书，避免回环地址反向解析在不同系统上产生不同主机名。
    private val filmUrl get() = "https://localhost:${server.port}/film".toHttpUrl()

    private fun copy(manual: Boolean, ranges: List<IntRange>, start: Int = 0): String = runBlocking {
        val task = plan(asset, null, null, auto = !manual, manual = manual)!!
        val out = ByteArrayOutputStream()
        out.write(body.take(start).toByteArray())
        copyGaps(task.asset.size, start.toLong(), { offset, buffer ->
            val pos = offset.toInt()
            val hit = ranges.firstOrNull { pos in it }
            if (hit == null) offset - (ranges.firstOrNull { it.first > pos }?.first ?: body.length)
            else body.substring(pos, hit.last + 1).toByteArray().copyInto(buffer).let { hit.last + 1L - pos }
        }, {
            StreamCalls(VideoLink(client, filmUrl, 16)).stream { n, _ -> bytes += n }
        }, {}) { offset, block, n, _ ->
            assertEquals(out.size().toLong(), offset)
            out.write(block, 0, n)
        }
        out.toString("UTF-8")
    }

    private fun response(first: Int, last: Int) = MockResponse().setResponseCode(206)
        .setHeader("Content-Range", "bytes $first-$last/16").setBody(body.substring(first, last + 1))

    @Test fun bothSourcesUseZeroSparseAndCold() {
        for (manual in listOf(true, false)) {
            bytes = 0
            val before = server.requestCount
            assertEquals(body, copy(manual, listOf(0..15)))
            assertEquals(0, bytes)
            assertEquals(before, server.requestCount)
            server.enqueue(response(4, 6))
            server.enqueue(response(10, 13))
            assertEquals(body, copy(manual, listOf(0..3, 7..9, 14..15)))
            assertEquals("bytes=4-6", server.takeRequest().getHeader("Range"))
            assertEquals("bytes=10-13", server.takeRequest().getHeader("Range"))
            assertEquals(7, bytes)
            bytes = 0
            server.enqueue(response(0, 15))
            assertEquals(body, copy(manual, emptyList()))
            assertEquals("bytes=0-15", server.takeRequest().getHeader("Range"))
            assertEquals(16, bytes)
        }
    }

    @Test fun resumeRefreshAndIgnoredRange() {
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(response(5, 15))
        assertEquals(body, copy(true, emptyList(), 5))
        repeat(2) { assertEquals("bytes=5-15", server.takeRequest().getHeader("Range")) }
        assertEquals(11, bytes)
        bytes = 0
        server.enqueue(MockResponse().setBody(body))
        assertEquals(body, copy(false, emptyList(), 5))
        assertEquals(16, bytes)
    }

    @Test fun handoffAfterCommittedBlock() = runBlocking {
        val blockSize = 256 * 1024
        val source = ByteArray(blockSize + 1024) { it.toByte() }
        val size = source.size.toLong()
        fun enqueue(start: Int) {
            server.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes $start-${size - 1}/$size")
                .setBody(okio.Buffer().write(source, start, source.size - start)))
        }
        enqueue(0)
        enqueue(blockSize)
        val out = ByteArrayOutputStream()
        fun stream() = StreamCalls(VideoLink(client, filmUrl, size)).stream { n, _ -> bytes += n }
        try {
            copyGaps(size, 0, { offset, _ -> offset - size }, { stream() }, {
                if (out.size() > 0) throw YieldDownload()
            }) { _, block, n, _ -> out.write(block, 0, n) }
            fail()
        } catch (_: YieldDownload) {
            assertEquals(blockSize, out.size())
        }
        val prefix = out.toByteArray()
        out.reset()
        copyGaps(size, 0, { offset, buffer ->
            if (offset == 0L) {
                prefix.copyInto(buffer)
                prefix.size.toLong()
            } else offset - size
        }, { stream() }, {}) { _, block, n, _ -> out.write(block, 0, n) }
        assertArrayEquals(source, out.toByteArray())
        assertEquals(size, bytes.toLong())
        assertEquals("bytes=0-${size - 1}", server.takeRequest().getHeader("Range"))
        assertEquals("bytes=$blockSize-${size - 1}", server.takeRequest().getHeader("Range"))
    }

    @Test fun rejectsLoopbackIpMissingFromCertificate() {
        server.enqueue(response(0, 15))
        val wrongHost = filmUrl.newBuilder().host("127.0.0.1").build()
        val failure = assertThrows(StreamFailure::class.java) {
            StreamCalls(VideoLink(client, wrongHost, 16)).stream().use { it.open(0, 16) }
        }
        assertEquals(Problem.CERTIFICATE, failure.problem)
        assertEquals(0, server.requestCount)
    }

    @Test fun wrongRangeAndTruncation() {
        server.enqueue(response(1, 15))
        assertEquals(Problem.DAMAGED, assertThrows(StreamFailure::class.java) { copy(true, emptyList()) }.problem)
        server.enqueue(response(0, 15).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        assertEquals(Problem.NETWORK, assertThrows(StreamFailure::class.java) { copy(false, emptyList()) }.problem)
    }
}
