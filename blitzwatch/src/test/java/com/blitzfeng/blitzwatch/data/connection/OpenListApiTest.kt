package com.blitzfeng.blitzwatch.data.connection

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

internal class OpenListApiTest : LocalSite() {
    @Test fun normalizeOnlySafeSites() {
        assertEquals("https://example.test/", parseSite("HTTPS://EXAMPLE.test:443").toString())
        assertEquals("https://example.test:8443/a/b/", parseSite("https://example.test:8443/a/b/").toString())
        for (raw in listOf(
            "http://host", "https://@host", "https://a:b@host", "https://host?q", "https://host#",
            "https://host/a/../b", "https://host/%2e", "https://host/a%2fb", "https://host/a%5cb",
            "https://host/%252e%252e", "https://host/%25%32%66", "https://host\\@other/",
            "https://host/a//b", "https:///host", "https://host:0", "https://host/%00",
        )) rejects(Problem.ADDRESS) { parseSite(raw) }
    }

    @Test fun onlyLoginHasPasswordAndOnlyMeHasToken() = runBlocking<Unit> {
        token()
        ok("""{"id":42,"role":0,"disabled":false,"permission":5379}""")
        val password = java.util.UUID.randomUUID().toString()
        assertEquals(42L, api.login(site, "reader", password).accountId)
        server.takeRequest().also {
            assertEquals("POST", it.method)
            assertEquals("/mount/path/api/auth/login", it.path)
            assertNull(it.getHeader("Authorization"))
            assertTrue(it.body.readUtf8() == """{"username":"reader","password":"$password"}""")
        }
        server.takeRequest().also {
            assertEquals("GET", it.method)
            assertEquals("/mount/path/api/me", it.path)
            assertTrue(secret == it.getHeader("Authorization"))
        }
    }

    @Test fun refuseIncompleteOrWritableIdentity() {
        val good = """"id":42,"role":0,"disabled":false,"permission":0"""
        val invalid = listOf(
            good.replace("42", "0"), good.replace("false", "true"), good.replace("false", "\"false\""),
            good.replace("role\":0", "role\":1"), good.replace("role\":0", "role\":2"),
            good.replace("42", "1.2"), good.replace("42", "\"42\""),
        ) + good.split(",").map { good.split(",").minus(it).joinToString(",") } +
            listOf(2,3,4,5,6,7,9,11,13,14,15,16,32,63).map { good.dropLast(1) + (1L shl it) }
        for (fields in invalid) {
            ok("{$fields}")
            rejects(Problem.ACCOUNT) { api.recheck(session) }
        }
        ok("""{$good,"permission":0}""")
        rejects(Problem.RESPONSE) { api.recheck(session) }
        error(401)
        rejects(Problem.LOGIN) { api.login(site, "reader", secret) }
        assertEquals(invalid.size + 2, server.requestCount)
    }

    @Test fun rejectCertificateRedirectBadBodyAndTimeout() {
        val untrusted = OpenListApi(openListClient().newBuilder().dns(client.dns).proxy(java.net.Proxy.NO_PROXY).build())
        rejects(Problem.CERTIFICATE) { untrusted.login(site, "reader", secret) }
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/elsewhere"))
        rejects(Problem.REDIRECT) { api.recheck(session) }
        assertEquals(1, server.requestCount)
        server.enqueue(MockResponse().setBody(secret))
        rejects(Problem.RESPONSE) { api.recheck(session) }
        server.enqueue(MockResponse().setChunkedBody("x".repeat(1024 * 1024 + 1), 8192))
        rejects(Problem.RESPONSE) { api.recheck(session) }
        val short = OpenListApi(client.newBuilder().callTimeout(300, TimeUnit.MILLISECONDS).build())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        rejects(Problem.NETWORK) { short.recheck(session) }
    }

    @Test fun cancelWhileReading() = runBlocking {
        server.enqueue(MockResponse().setBody(secret).throttleBody(1, 1, TimeUnit.SECONDS))
        val job = launch(Dispatchers.IO) { api.recheck(session) }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        withTimeout(3000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
    }
}
