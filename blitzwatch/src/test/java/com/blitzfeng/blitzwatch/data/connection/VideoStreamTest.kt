package com.blitzfeng.blitzwatch.data.connection

import com.blitzfeng.blitzwatch.data.library.Asset
import com.blitzfeng.blitzwatch.data.library.HomeRevision
import com.blitzfeng.blitzwatch.playback.RetryBudget
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

internal class VideoStreamTest : LocalSite() {
    private val hash = "b".repeat(64)
    private val video = Asset("local", "02", "video", "media/bb/$hash.mp4", hash, 8)
    private val revision get() = HomeRevision(LibraryScope(site.toString(), 42, "demo"), "local", 1, "v1", hash, 3)
    private val path = "/v1/demo/${video.path}"
    private val url get() = "/mount/path/p/disk$path?sign=$secret"

    private fun address(raw: String = url, size: Int = 8) =
        ok("""{"raw_url":"$raw","size":$size,"is_dir":false}""")

    private fun link(): VideoLink = runBlocking {
        address()
        api.video(session, revision, video).also {
            val apiRequest = server.takeRequest()
            assertTrue(apiRequest.getHeader("Authorization") == secret)
            assertEquals("/mount/path/api/fs/get", apiRequest.path)
            assertEquals("""{"path":"$path"}""", apiRequest.body.readUtf8())
        }
    }

    @Test fun checksIdentityBeforeResolvingAndRejectsChangedOrUnsafeUrls() {
        for (asset in listOf(video.copy(role = "live"), video.copy(localId = "other"),
            video.copy(path = "../$path"), video.copy(sha256 = "c".repeat(64)), video.copy(size = -1))) {
            rejects(Problem.SIGNATURE) { api.video(session, revision, asset) }
        }
        rejects(Problem.UNLOCK) { api.video(Session(site, 7, secret), revision, video) }
        assertEquals(0, server.requestCount)
        for (raw in listOf("https://invalid.invalid$url", url.replace("mount", "other"),
            url.substringBefore('?'), url.replace("demo", "other"), url.replace("disk", "%2e%2e"))) {
            address(raw)
            rejects(Problem.SIGNATURE) { api.video(session, revision, video) }
        }
        address(size = 9)
        rejects(Problem.DAMAGED) { api.video(session, revision, video) }
        error(401)
        rejects(Problem.EXPIRED) { api.video(session, revision, video) }
    }

    @Test fun rangeAndIgnoredRangeYieldSameBytesWithoutToken() {
        val calls = StreamCalls(link())
        for (response in listOf(
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 2-4/8").setBody("234"),
            MockResponse().setBody("01234567"),
        )) {
            server.enqueue(response)
            calls.stream().use {
                assertEquals(3L, it.open(2, 3))
                val buffer = ByteArray(6)
                assertEquals(3, it.read(buffer, 1, 5))
                assertEquals("234", String(buffer, 1, 3))
                assertEquals(-1, it.read(buffer, 0, 4))
            }
            val get = server.takeRequest()
            assertEquals("bytes=2-4", get.getHeader("Range"))
            assertNull(get.getHeader("Authorization"))
            assertTrue(get.path == url)
        }
    }

    @Test fun wrongRangeTruncationRedirectAndExpiryAreSanitized() {
        val calls = StreamCalls(link())
        for ((problem, response) in listOf(
            Problem.DAMAGED to MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-2/8").setBody("012"),
            Problem.DAMAGED to MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 2-4/9").setBody("234"),
            Problem.DAMAGED to MockResponse().setBody("123"),
            Problem.NETWORK to MockResponse().setBody("01234567").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            Problem.REDIRECT to MockResponse().setResponseCode(302).setHeader("Location", url),
            Problem.SIGN_EXPIRED to MockResponse().setResponseCode(403).setBody(secret),
            Problem.NETWORK to MockResponse().setResponseCode(503).setHeader("Retry-After", "0"),
        )) {
            server.enqueue(response)
            val error = assertThrows(StreamFailure::class.java) {
                calls.stream().use {
                    it.open(2, 3)
                    while (it.read(ByteArray(8), 0, 8) != -1) Unit
                }
            }
            assertEquals(problem, error.problem)
            assertNull(error.cause)
            assertFalse(error.stackTraceToString().contains(secret))
        }
        assertEquals(8, server.requestCount)
    }

    @Test fun cancelInterruptsHeadersAndBlocksFutureReads() = runBlocking {
        val calls = StreamCalls(link())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val pending = async(Dispatchers.IO) { runCatching { calls.stream().open(0, -1) }.exceptionOrNull() }
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        calls.cancel()
        assertTrue(withTimeout(2000) { pending.await() } is StreamFailure)
        assertThrows(StreamFailure::class.java) { calls.stream().open(0, -1) }
        assertEquals(2, server.requestCount)
    }

    @Test fun signatureRenewalCountsAgainstTheSameBudget() {
        val budget = RetryBudget()
        assertEquals(500L, budget.backoff(Problem.SIGN_EXPIRED))
        assertNull(budget.backoff(Problem.SIGN_EXPIRED))
        assertEquals(1000L, budget.backoff(Problem.NETWORK))
        assertNull(budget.backoff(Problem.NETWORK))
        val other = RetryBudget()
        assertNull(other.backoff(Problem.EXPIRED))
        repeat(2) { assertNotNull(other.backoff(Problem.NETWORK)) }
        assertNull(other.backoff(Problem.SIGN_EXPIRED))
    }

    @Test fun cancellingBlockedBodyDoesNotWaitForReadTimeout() = runBlocking {
        val calls = StreamCalls(link())
        // 延迟仍超过下方的 2 秒取消上限，同时给 MockWebServer 的 5 秒关停留出余量。
        server.enqueue(MockResponse().setBody("01234567").setBodyDelay(3, TimeUnit.SECONDS))
        val started = CompletableDeferred<Unit>()
        val pending = async(Dispatchers.IO) {
            calls.stream().use {
                it.open(0, -1)
                started.complete(Unit)
                runCatching { it.read(ByteArray(8), 0, 8) }.exceptionOrNull()
            }
        }
        withTimeout(3000) { started.await() }
        calls.cancel()
        assertTrue(withTimeout(2000) { pending.await() } is StreamFailure)
    }
}
