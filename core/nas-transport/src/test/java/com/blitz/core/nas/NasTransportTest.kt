package com.blitz.core.nas

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private val site = siteAddress("https://nas.example.org:5245/")
private val dav = site.resolve("/dav/")!!
private val request = Request.Builder().url(dav).header("Authorization", "local-dummy").build()
private val baseConfig = HomeConfig(site, null, false, false)
private const val testTemplate = """
    network_name = "local-test"
    network_secret = "test-only-not-for-production"
    ipv4 = "10.5.6.3/24"
    uri = "udp://192.0.2.4:11010"
    [[port_forward]]
    bind_addr = "0.0.0.0:22"
    [flags]
    no_tun = false
"""

private class Store : ConfigStore {
    var config: HomeConfig? = baseConfig
    var invalid = false
    override fun load(): HomeConfig? { check(!invalid) { "local-dummy" }; return config }
    override fun save(value: HomeConfig) { config = value }
    override fun clear() { config = null }
}

private class NetworkProvider : Networks {
    private var callback: () -> Unit = {}
    var network = NetworkState(7, true, false)
        set(value) { field = value; callback() }
    override fun current() = network
    override fun observe(change: () -> Unit) { callback = change }
}

private class Harness(
    scope: CoroutineScope,
    private val target: InetSocketAddress = InetSocketAddress(LOOPBACK, 23000),
    builder: () -> OkHttpClient.Builder = { OkHttpClient.Builder() },
) {
    val store = Store()
    val networks = NetworkProvider()
    val starts = AtomicInteger()
    val stops = AtomicInteger()
    var onConnect: suspend () -> Unit = {}
    val transport = NasTransport(store, networks, NasNode.WATCH, Connector { _, _, _, report ->
        starts.incrementAndGet()
        report("正在连接")
        onConnect()
        HomePath(NasRoute.LAN, target, "局域网", close = { stops.incrementAndGet() })
    }, scope, 100, builder, scope.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as CoroutineDispatcher)

    suspend fun lease() = transport.acquire(dav, NasUse.WEBDAV)
}

private suspend fun failure(reason: NasError, action: suspend () -> Unit) {
    val error = runCatching { action() }.exceptionOrNull()
    assertTrue("未报告预期的家庭传输异常，实际类型 ${error?.javaClass}", error is NasFailure)
    assertEquals(reason, (error as NasFailure).reason)
    assertFalse(error.message!!.contains("local-dummy"))
    assertNull(error.cause)
}

@OptIn(ExperimentalCoroutinesApi::class)
class NasTransportTest {
    @Test fun onlyPrivateUnambiguousDefaultGateway() {
        fun gateway(vararg addresses: String) = privateGateway(addresses.map { InetAddress.getByName(it) })
        assertEquals("172.28.2.1", gateway("172.28.2.1", "fe80::1")!!.hostAddress)
        assertNull(gateway("10.0.0.1", "10.0.1.1"))
        for (value in listOf("127.0.0.1", "169.254.3.1", "192.0.2.2", "172.32.2.1", "::1"))
            assertNull(gateway(value))
    }

    @Test fun templateIsRebuiltForIndependentNodes() {
        val profile = EasyTierProfile.parse(testTemplate)
        assertEquals("10.5.7.1", profile.target)
        assertEquals(3, NasNode.entries.map { it.address }.distinct().size)
        assertEquals(3, NasNode.entries.map { it.instance }.distinct().size)
        for (node in NasNode.entries) {
            val text = profile.config(14882, compact = true, node = node)
            for (value in listOf("10.5.6.${node.address}/24", node.instance, "10.5.7.1:5245", "127.0.0.1:14882",
                "no_tun = true", "disable_relay_data = true", "p2p_only = true", "enable_quic_proxy = true",
                "enable_ipv6 = true", "stun_servers_v6")) assertTrue(value, value in text)
            assertFalse("0.0.0.0:22" in text || "no_tun = false" in text)
        }
        assertTrue("10.5.6.12/24" in profile.config(32000, node = NasNode.WATCH, address = 12))
        for (bad in listOf(1, 3, 8, 9, 255))
            assertTrue(runCatching { profile.config(32000, node = NasNode.WATCH, address = bad) }.isFailure)
        for (bad in listOf(testTemplate.repeat(2), testTemplate.replace("5.6.3", "999.6.3"),
            testTemplate.replace("2.4:", "2.999:"), testTemplate.replace("11010", "11011"),
            testTemplate.replace("local-test", "x\\\""), testTemplate + "x".repeat(65537)))
            assertTrue(runCatching { EasyTierProfile.parse(bad) }.isFailure)
    }

    @Test fun targetAndCredentialScopes() {
        for (invalid in listOf("http://nas.example.org:5245/", "https://127.0.0.1:5245/",
            "https://nas.example.org", "https://nas.example.org:5245/../", "https://u@nas.example.org:5245/",
            "https://nas.example.org:5245/?key=x", "https://nas.example.org:5245/#data"))
            assertTrue(runCatching { siteAddress(invalid) }.isFailure)
        assertTrue(allowed(site, NasUse.WEBDAV, request))
        for (path in listOf("/dav2/", "/dav/foo%2fbar", "/dav/%252e%252e", "//other.example.org:5245/dav/",
            "/dav/?secret=1", "/dav/#fragment", "/api/me"))
            assertFalse(allowed(site, NasUse.WEBDAV, request.newBuilder().url(site.resolve(path)!!).build()))
        assertFalse(allowed(site, NasUse.WEBDAV, request.newBuilder().delete().build()))
        assertFalse(allowed(site, NasUse.WEBDAV, request.newBuilder().header("Host", "other.example.org").build()))
        val file = request.newBuilder().url(site.resolve("/d/f.mp4?sign=local")!!)
        assertFalse(allowed(site, NasUse.OPENLIST, file.build()))
        assertTrue(allowed(site, NasUse.OPENLIST, file.removeHeader("Authorization").build()))
        assertFalse(allowed(site, NasUse.OPENLIST, request))
        assertFalse(allowed(site, null, request.newBuilder().url(site.resolve(PUBLIC_PATH)!!).build()))
    }

    @Test fun fullDiskLeaseStaysInsideItsOwnBackupFolder() = runTest {
        val h = Harness(backgroundScope)
        val root = site.resolve(FULL_DISK_BACKUP)!!
        fun write(path: String) = request.newBuilder().url(site.resolve(path)!!).put("test".toRequestBody()).build()
        val folder = h.transport.acquire(root, NasUse.WEBDAV)
        val dedicated = h.lease()
        try {
            assertSame(dedicated.client.connectionPool, folder.client.connectionPool)
            val upload = write("/dav/BlitzDownloader/v1/demo/commits/1-v1.json")
            assertTrue(allowed(root, NasUse.WEBDAV, upload))
            assertTrue(allowed(root, NasUse.WEBDAV, request.newBuilder().url(root)
                .method("PROPFIND", "".toRequestBody()).build()))
            failure(NasError.TARGET) { dedicated.client.newCall(upload).execute().close() }
            for (path in listOf("/dav/v1/a", "/dav/Media/a", "/dav/BlitzDownloader/other",
                "/dav/BlitzDownloader/v1/../../a", "/dav/BlitzDownloader/v1", "/dav/BlitzDownloader2/v1/a")) {
                failure(NasError.TARGET) { folder.client.newCall(write(path)).execute().close() }
            }
            failure(NasError.TARGET) { h.transport.acquire(site.resolve("/dav/Media/")!!, NasUse.WEBDAV) }
        } finally {
            folder.close()
            dedicated.close()
        }
    }

    @Test fun concurrentLeasesAndIdleReuse() = runTest {
        val h = Harness(backgroundScope)
        val (a, b) = awaitAll(async { h.lease() }, async { h.lease() })
        assertSame(a.client.connectionPool, b.client.connectionPool)
        assertNotSame(a.client.dispatcher, b.client.dispatcher)
        a.close()
        a.close()
        advanceTimeBy(200)
        b.guard()
        assertEquals(0, h.stops.get())
        b.close()
        advanceTimeBy(90)
        val c = h.lease()
        advanceTimeBy(100)
        assertEquals(1, h.starts.get())
        assertEquals(0, h.stops.get())
        c.close()
        advanceTimeBy(101)
        assertEquals(1, h.stops.get())
        h.lease().close()
        assertEquals(2, h.starts.get())
    }

    @Test fun noCrossGenerationOrMobileReuse() = runTest {
        val h = Harness(backgroundScope)
        val old = h.lease()
        h.networks.network = NetworkState(7, false, true, mobileId = 3)
        failure(NasError.NETWORK_CHANGED) { old.guard() }
        runCurrent()
        val mobile = h.lease()
        assertNotSame(old.client.connectionPool, mobile.client.connectionPool)
        failure(NasError.WIFI_REQUIRED) { h.transport.acquire(dav, NasUse.WEBDAV, wifiOnly = true) }
        failure(NasError.TARGET) { h.transport.acquire(dav, NasUse.OPENLIST) }
        mobile.guard()
        h.transport.disconnect()
        failure(NasError.CLOSED) { mobile.guard() }
        runCurrent()
        assertEquals(2, h.stops.get())
    }

    @Test fun damagedAndRemovedConfigurationInvalidateLeases() = runTest {
        val h = Harness(backgroundScope)
        val old = h.lease()
        h.store.invalid = true
        failure(NasError.STORAGE) { h.transport.savedSite() }
        failure(NasError.STORAGE) { old.guard() }
        assertFalse(h.transport.status.value.contains("local-dummy"))
        runCurrent()
        h.store.invalid = false
        val next = h.lease()
        h.transport.replace(null)
        failure(NasError.CLOSED) { next.guard() }
        failure(NasError.UNCONFIGURED) { h.lease() }
    }

    @Test fun cancellationWhileJoiningAllowsAnotherAttempt() = runTest {
        val h = Harness(backgroundScope)
        val joined = CompletableDeferred<Unit>()
        h.onConnect = { joined.complete(Unit); awaitCancellation() }
        val first = launch { h.lease() }
        joined.await()
        first.cancelAndJoin()
        runCurrent()
        h.onConnect = {}
        h.lease().close()
        assertEquals(2, h.starts.get())
    }

    @Test fun disconnectRevokesBothJoiningAndQueuedCalls() = runTest {
        val h = Harness(backgroundScope)
        val joining = CompletableDeferred<Unit>()
        h.onConnect = { joining.complete(Unit); awaitCancellation() }
        val first = async { failure(NasError.CLOSED) { h.lease() } }
        joining.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { failure(NasError.CLOSED) { h.lease() } }
        assertEquals(site.toString(), h.transport.savedSite())
        h.transport.disconnect()
        first.await()
        second.await()
        assertEquals(1, h.starts.get())
    }

    @Test fun anotherSavedSiteNeverBorrowsOldRoute() = runTest {
        val h = Harness(backgroundScope)
        val first = h.lease()
        val replacement = siteAddress("https://another.example.org:5245/")
        h.store.config = HomeConfig(replacement, null, false, false)
        val other = h.transport.acquire(replacement, NasUse.OPENLIST)
        assertNotSame(first.client.connectionPool, other.client.connectionPool)
        failure(NasError.CLOSED) { first.guard() }
        other.close()
    }

    @Test fun policyAndTimeoutFailuresStayLocal() = runTest {
        val h = Harness(backgroundScope)
        val normal = OkHttpClient()
        for (reason in listOf(NasError.JOIN, NasError.POLICY, NasError.DIRECT, NasError.QUIC)) {
            h.onConnect = { throw NasFailure(reason) }
            failure(reason) { h.lease() }
            assertEquals(reason.hint, h.transport.status.value)
            runCurrent()
        }
        assertTrue(normal.followRedirects)
        assertSame(Dns.SYSTEM, normal.dns)
        assertNull(normal.proxy)
    }

    private fun https(block: suspend (MockWebServer, InetSocketAddress, () -> OkHttpClient.Builder) -> Unit) {
        val leaf = HeldCertificate.Builder().addSubjectAlternativeName(site.host).build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(leaf).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(leaf.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(serverKeys.sslSocketFactory(), false)
            server.start(LOOPBACK, 0)
            val target = InetSocketAddress(LOOPBACK, server.port)
            runBlocking {
                block(server, target) { OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager) }
            }
        }
    }

    @Test fun httpsProbeAndRedirectKeepCredentialsIsolated() = https { server, target, builder ->
        server.enqueue(MockResponse().setBody("""{"code":200,"data":{}}"""))
        probe(site, target, 5000, builder())
        val preflight = server.takeRequest()
        assertEquals(PUBLIC_PATH, preflight.path)
        assertEquals("nas.example.org:5245", preflight.getHeader("Host") ?: preflight.getHeader(":authority"))
        assertNull(preflight.getHeader("Authorization"))
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "https://other.example.org/"))
        val client = builder().forHome(site, NasUse.WEBDAV, target) {}.build()
        client.newCall(request).execute().use { assertEquals(302, it.code) }
        assertEquals("local-dummy", server.takeRequest().getHeader("Authorization"))
        failure(NasError.TARGET) {
            client.newCall(request.newBuilder().url("https://other.example.org:5245/dav/").build()).execute().close()
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun wrongCertificateAndInvalidPublicResponseFailClosed() = https { server, target, builder ->
        failure(NasError.CERTIFICATE) {
            probe(siteAddress("https://other.example.org:5245/"), target, 5000, builder())
        }
        assertEquals(0, server.requestCount)
        for (body in listOf("<html>login</html>", """{"code":"200","data":{}}""", """{"code":200}""")) {
            server.enqueue(MockResponse().setBody(body))
            failure(NasError.PROBE) { probe(site, target, 5000, builder()) }
        }
    }

    @Test fun consecutiveLeasesReuseTheTlsConnection() = https { server, target, builder ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val h = Harness(scope, target, builder)
        try {
            repeat(2) { index ->
                server.enqueue(MockResponse().setBody("ok"))
                h.lease().use { lease ->
                    lease.client.newCall(request).execute().use { assertEquals("ok", it.body!!.string()) }
                }
                assertEquals(index, server.takeRequest().sequenceNumber)
            }
        } finally {
            h.transport.disconnect()
            scope.coroutineContext.job.children.toList().joinAll()
            scope.cancel()
        }
    }

    @Test fun serviceUnavailableNeverReplaysWrite() = https { server, target, builder ->
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse())
        val client = builder().forHome(site, NasUse.WEBDAV, target) {}.build()
        val write = request.newBuilder().url(dav.resolve("v1/demo/file")!!).put("payload".toRequestBody()).build()
        try {
            client.newCall(write).execute().use { assertEquals(503, it.code) }
        } catch (_: IOException) {}
        assertEquals(1, server.requestCount)
    }

    @Test fun cancellationInterruptsBlockedSiblingPool() = https { server, target, builder ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val h = Harness(scope, target, builder)
            val independent = h.lease()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val operation = scope.launch {
                h.transport.withLease(dav, NasUse.WEBDAV) { lease ->
                    lease.client.newBuilder().connectionPool(lease.register(ConnectionPool())).build()
                        .newCall(request).execute().use { fail("阻塞请求不应成功") }
                }
            }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(3000) { operation.cancelAndJoin() }
            independent.guard()
            independent.close()
        } finally { scope.cancel() }
    }
}
