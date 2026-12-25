package com.blitzfeng.blitzwatch.data.connection

import com.blitzfeng.blitzwatch.data.library.Cover
import okio.ByteString.Companion.decodeBase64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test

internal class CoverRequestTest : LocalSite() {
    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        .decodeBase64()!!.toByteArray()
    private val hash = png.toByteString().sha256().hex()
    private val image = Cover("media/${hash.take(2)}/$hash.png", hash, png.size.toLong())
    private val path = "/v1/demo/${image.path}"
    private fun link(prefix: String = "/mount/path/d") =
        ok("""{"is_dir":false,"raw_url":"$prefix$path?sign=temporary"}""")
    private fun connection() = CloudConnectionRepository(object : ConnectionStore {
        override fun read() = SavedConnection(session, "demo")
        override fun write(value: SavedConnection) = error("只读")
    }, api)

    @Test fun scopedReadRefreshesExpiredSignatureAndUsesOnlyCover() {
        val scope = SavedConnection(session, "demo").scope
        val cloud = connection()
        rejects(Problem.UNLOCK) { cloud.cover(scope.copy(accountId = 1), image) }
        link()
        server.enqueue(MockResponse().setResponseCode(403))
        link()
        server.enqueue(MockResponse().setBody(Buffer().write(png)))
        assertArrayEquals(png, runBlocking { cloud.cover(scope, image) })
        assertEquals(4, server.requestCount)
        repeat(2) {
            val lookup = server.takeRequest()
            assertEquals("/mount/path/api/fs/get", lookup.path)
            assertEquals("""{"path":"$path"}""", lookup.body.readUtf8())
            val file = server.takeRequest()
            assertNull(file.getHeader("Authorization"))
            assertEquals("/mount/path/d$path?sign=temporary", file.path)
        }
    }

    @Test fun boundsIntegrityAndPathChecks() {
        for (bad in listOf("../private", "versions/v/backup.db", image.path.replace(".png", ".mp4"))) {
            rejects(Problem.SIGNATURE) { api.cover(session, "demo", image.copy(path = bad)) }
        }
        rejects(Problem.SIGNATURE) { api.cover(session, "../other", image) }
        rejects(Problem.DAMAGED) { api.cover(session, "demo", image.copy(size = 4194305)) }
        assertEquals(0, server.requestCount)
        for (prefix in listOf("/d", "https://example.invalid/mount/path/d", "/mount/path/d/../d")) {
            link(prefix)
            rejects(Problem.SIGNATURE) { api.cover(session, "demo", image) }
        }
        for (size in listOf(png.size - 1, png.size, png.size + 1)) {
            link()
            server.enqueue(MockResponse().setChunkedBody(Buffer().write(ByteArray(size)), 7))
            rejects(Problem.DAMAGED) { api.cover(session, "demo", image) }
        }
        error(401)
        rejects(Problem.EXPIRED) { api.cover(session, "demo", image) }
    }

    @Test fun cancellationWhileWaitingForImage() = runBlocking {
        link()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch(Dispatchers.IO) { api.cover(session, "demo", image) }
        repeat(2) { assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }
}
