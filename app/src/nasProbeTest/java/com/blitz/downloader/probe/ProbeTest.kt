package com.blitz.downloader.probe

import com.blitz.downloader.cloud.Account
import com.blitz.downloader.cloud.WebDav
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import okhttp3.*
import okhttp3.mockwebserver.*
import okhttp3.tls.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import javax.net.ssl.SSLException

class ProbeTest {
    @Test fun performanceIncludesGapsAndExcludesPreflight() {
        val meter = ReadMeter(5000,1048576L,30000L)
        meter.progress(524288)
        meter.record(524288,5000,5500,false)
        assertEquals(1,meter.sample(6000).size)
        assertEquals(0.0,meter.sample(7000).last().rate,0.0)
        meter.progress(524288)
        meter.record(524288,6000,7000,true)
        assertEquals(524288L,meter.overlapping())
        assertEquals(4.194304, meter.mbps, 0.000001)
        assertTrue(meter.detail().contains("1000 ms"))
    }

    @Test fun performanceStopsExactlyAtBudget() {
        val budget = ReadBudget(300001,4194304,96L*1048576)
        val slices = generateSequence { budget.claim() }.toList()
        assertEquals(96L*1048576,slices.sumOf { it.length.toLong() })
        assertTrue(slices.all { it.length in 1..300001 })
        assertNull(budget.claim())
    }

    @Test fun planBudgetsAndMode() {
        val p = SpeedPlan()
        assertEquals(listOf(1,2,4,8),p.groups(Mode.NAS))
        assertEquals(listOf(2),p.groups(Mode.BOTH))
        assertEquals(listOf(8),p.copy(compare=false,lanes=8).groups(Mode.NAS))
        assertTrue(runCatching { p.copy(mib=4096) }.isFailure)
    }

    @Test fun pumpReservesAcrossWorkers() = kotlinx.coroutines.runBlocking {
        val meter = ReadMeter(0,33L*1024+1,5000)
        val offsets = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val ready = java.util.concurrent.CountDownLatch(8)
        pumpReads(8,50000,1024,meter,{10L}, { part ->
            ready.countDown()
            assertTrue(ready.await(5,java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(offsets.add(part.offset))
            part.length
        },{_,_->false},{},{})
        assertEquals(34,offsets.size)
        assertEquals(meter.limit,meter.bytes)
    }

    @Test fun pumpStopsDispatchAtDeadline() = kotlinx.coroutines.runBlocking {
        val meter = ReadMeter(0,10240,1000)
        var t = 0L
        pumpReads(1,8192,1024,meter,{t},{ t+=600; it.length },{_,_->false},{},{})
        assertEquals(2048L,meter.bytes)
    }

    @Test fun streamLargeSegmentAndRejectExtraBody() = withServer { server,nas ->
        val size = 4194304
        val f = "clip.mp4" to size.toLong()
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes 0-4194303/$size")
            .setBody(okio.Buffer().write(ByteArray(size))))
        var total = 0
        assertEquals(size,nas.read(f,0,size) { total+=it })
        assertEquals(size,total)
        assertEquals("bytes=0-4194303",server.takeRequest().getHeader("Range"))
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes 0-2/$size").setBody("abcd"))
        assertTrue(runCatching { nas.read(f,0,3) }.isFailure)
        assertTrue(runCatching { nas.read(f,0,size+1) }.isFailure)
    }

    private val profile = """
        ipv4 = "10.10.20.7/24"
        network_name = "testing"
        network_secret = "dummy-for-local-test"
        uri = "udp://192.0.2.1:11010"
        [[port_forward]]
        bind_addr = "0.0.0.0:22"
    """.trimIndent()

    @Test fun parallelBatchRespectsFileAndTrafficLimits() {
        val budget = ReadBudget(1048577,1048576,2200000)
        assertEquals(Slice(0,1048576),budget.claim())
        assertEquals(Slice(1048576,1),budget.claim())
        assertEquals(Slice(0,1048576),budget.claim())
        assertEquals(Slice(1048576,1),budget.claim())
        assertEquals(Slice(0,102846),budget.claim())
        assertNull(budget.claim())
    }

    @Test fun stagesKeepFirstObservationAndRedact() {
        val stages = JoinProgress("10.10.21.1")
        val json = """{"map":{"a":{"myNodeInfo":{"stunInfo":{"udpNatType":"Restricted"}},"routes":[{"proxy_cidrs":["10.10.21.1/32"]}],"peers":[{"conns":[{}]}]}}}"""
        stages.observe(json,1400)
        stages.observe(json,8000)
        assertEquals("首个节点 1400 ms · UDP NAT 1400 ms · 家庭路由 1400 ms",stages.summary())
        val parsed = Profile.parse(profile)
        assertFalse("stun_servers" in parsed.config(30000))
        assertTrue("stun.miwifi.com" in parsed.config(30000,true))
    }

    @Test fun v6IsOptionalAndCompactPreservesV6Discovery() {
        val parsed = Profile.parse(profile)
        val dual = parsed.config(30000,true)
        assertTrue("enable_ipv6 = true" in dual && "stun_servers_v6" in dual)
        assertTrue("udp://192.0.2.1:11010" in dual)
        val legacy = parsed.config(30000,true,false)
        assertTrue("enable_ipv6 = false" in legacy && "stun_servers_v6" !in legacy)
    }

    @Test fun pathsOnlyUseHomePeerAndDoNotLeakAddresses() {
        val json = """{"map":{"x":{"routes":[{"peerId":2,"cost":1,"proxyCidrs":["10.10.21.1/32"]}],"peers":[
            {"peerId":1,"conns":[{"tunnel":{"remoteAddr":"udp://192.0.2.1:11010"}}]},
            {"peerId":2,"conns":[{"connId":"private","stats":{"rxBytes":"123"},"tunnel":{"resolvedRemoteAddr":{"url":"udp://[2001:db8::1]:23133"}}},
            {"isClosed":true,"tunnel":{"remoteAddr":"udp://192.0.2.2:1234"}}]}]}}}"""
        val stats = PathStats()
        fun sample(s: String) = stats.observe(homeConnections(s,"10.10.21.1"))
        assertTrue("首次 IPv6" in sample(json))
        val result = sample(json.replace("123","1048699"))
        assertTrue("MiB" in result && "IPv4" !in result && "private" !in result && "2001:" !in result)
        assertTrue("当前 IPv4" in sample(json.replace("2001:db8::1","::ffff:192.0.2.2")))
    }

    @Test fun importOnlySelectedFields() {
        val config = Profile.parse(profile).config(30000)
        for (entry in listOf("no_tun = true","disable_relay_data = true","enable_quic_proxy = true",
            "p2p_only = true","10.10.20.8/24","127.0.0.1:30000","10.10.21.1:5245")) assertTrue(entry in config)
        assertFalse("0.0.0.0:22" in config)
        assertTrue(runCatching { Profile.parse(profile+"\nuri = \"bad\"") }.isFailure)
    }

    @Test fun routeNeedsDirectConnectionAndMatchingTarget() {
        val snapshot = """{"map":{"a":{"routes":[{"cost":1,"peer_id":19,"proxy_cidrs":["10.10.21.1/32"]}],"peers":[{"peer_id":19,"conns":[{}]}]}}}"""
        assertTrue(direct(snapshot,"10.10.21.1"))
        assertFalse(direct(snapshot.replace("cost\":1","cost\":2"),"10.10.21.1"))
        assertFalse(direct(snapshot,"10.10.21.11"))
        assertFalse(direct(snapshot.replace("[{}]","[]"),"10.10.21.1"))
        assertTrue(quic("""{"entries":[{"transport_type":"QUIC","state":"Connected"}]}"""))
        assertFalse(quic("""{"entries":[{"transport_type":"TCP","state":"Connected"}]}"""))
    }

    @Test fun evidenceRequiresCorrectMotionAndOverlap() {
        assertTrue(matchesMotion("""{"first":"left","last":"right"}"""))
        assertFalse(matchesMotion("""{"first":"right","last":"left"}"""))
        assertFalse(matchesMotion("200 OK"))
        assertTrue(overlaps(12,14,10,13))
        assertFalse(overlaps(10,11,11,13))
        assertFalse(overlaps(0,12,11,13))
        assertFalse(safeError(IOException("Bearer private-token")).contains("private-token"))
    }

    private val account = Account("https://nas.example.org:5245/dav/","test","dummy")
    @Test fun onlyReadOnlyTarget() {
        val root = account.root()
        fun permit(url: String, write: Boolean=false) = allowed(root,Request.Builder().url(url)
            .apply { if (write) delete() }.build())
        assertTrue(permit(root.toString()))
        assertFalse(permit(root.toString(),true))
        for (method in listOf("PUT","POST","PATCH","MKCOL","MOVE","COPY","PROPPATCH","LOCK","UNLOCK")) {
            val request = Request.Builder().url(root).method(method,FormBody.Builder().build()).build()
            assertFalse(method,allowed(root,request))
        }
        assertFalse(permit("https://nas.example.org:5245/dav/?op=write"))
        assertFalse(permit("https://nas.example.org:443/dav/"))
        assertFalse(permit("https://elsewhere.example.org:5245/dav/"))
        assertFalse(permit("https://nas.example.org:5245/dav/../private"))
    }

    private fun withServer(name:String="nas.example.org", base: OkHttpClient.Builder = OkHttpClient.Builder(), block:(MockWebServer,ReadOnlyNas)->Unit) {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName(name).build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trusted = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(serverKeys.sslSocketFactory(),false)
            server.start(InetAddress.getByName("127.0.0.1"),0)
            val builder = base.sslSocketFactory(trusted.sslSocketFactory(),trusted.trustManager)
            ReadOnlyNas(account,server.port,{},builder).use { block(server,it) }
        }
    }

    @Test fun tlsAndRange() = withServer { server,nas ->
        server.enqueue(MockResponse().setResponseCode(207).setBody("""<D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/Collections/clip.mp4</D:href></D:response></D:multistatus>"""))
        server.enqueue(MockResponse().setHeader("Content-Length",400000))
        val file = nas.sample("Collections")
        assertEquals("PROPFIND",server.takeRequest().method)
        assertEquals("HEAD",server.takeRequest().method)
        for (at in listOf(0,200000)) {
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes $at-${at+3}/400000").setBody("abcd"))
            assertEquals(4,nas.read(file,at.toLong(),4))
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/dav/Collections/clip.mp4", request.path)
            assertEquals("nas.example.org:5245",request.getHeader("Host") ?: request.getHeader(":authority"))
        }
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes 0-4/400000").setBody("abcd"))
        assertTrue(runCatching { nas.read(file,0,4) }.isFailure)
    }

    @Test fun rejectRedirect() = withServer { server,nas ->
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location","https://other.invalid/"))
        assertTrue(runCatching { nas.sample("Collections") }.isFailure)
        assertEquals(1,server.requestCount)
    }
    @Test fun wrongName() = withServer("untrusted.invalid") { server,nas ->
        assertTrue(runCatching { nas.sample("Collections") }.exceptionOrNull() is SSLException)
        assertEquals(0,server.requestCount)
    }

    @Test fun cancelledReadStopsWithoutExtraRequests() = withServer { server,nas ->
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val request = java.util.concurrent.FutureTask { runCatching { nas.read("clip.mp4" to 100L,0,10) }.isFailure }
        Thread(request).start()
        assertNotNull(server.takeRequest(4,java.util.concurrent.TimeUnit.SECONDS))
        nas.close()
        assertTrue(request.get(4,java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1,server.requestCount)
    }

    @Test fun cancellingHomeReadLeavesExistingVpsRequestRunning() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val trusted = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val release = CountDownLatch(1)
        MockWebServer().use { vps ->
            vps.useHttps(serverKeys.sslSocketFactory(),false)
            vps.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (!release.await(10,TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                    return MockResponse().setHeader("Content-Length",12345)
                }
            }
            vps.start(InetAddress.getByName("127.0.0.1"),0)
            val original = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
                .sslSocketFactory(trusted.sslSocketFactory(),trusted.trustManager).build()
            val dav = WebDav(Account("https://127.0.0.1:${vps.port}/dav/","backup","dummy-vps"), original.newBuilder())
            val task = FutureTask { dav.size("backup.mp4") }
            Thread(task).start()
            try {
                val existing = requireNotNull(vps.takeRequest(4,TimeUnit.SECONDS))
                assertEquals("HEAD",existing.method)
                assertEquals("/dav/backup.mp4",existing.path)
                // 即使以已有客户端为基础构建，探针也必须独立管理连接和取消范围。
                withServer(base = original.newBuilder()) { home, nas ->
                    home.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                    val read = FutureTask { runCatching { nas.read("clip.mp4" to 100L,0,10) }.isFailure }
                    Thread(read).start()
                    val request = requireNotNull(home.takeRequest(4,TimeUnit.SECONDS))
                    assertEquals("GET",request.method)
                    assertEquals("/dav/clip.mp4",request.path)
                    assertEquals(Credentials.basic("test","dummy"),request.getHeader("Authorization"))
                    nas.close()
                    assertTrue(read.get(4,TimeUnit.SECONDS))
                    assertTrue(runCatching { nas.sample("Collections") }.isFailure)
                    assertEquals(1,home.requestCount)
                }
                assertFalse(task.isDone)
            } finally {
                release.countDown()
            }
            assertEquals(12345L,task.get(4,TimeUnit.SECONDS))
            assertEquals(1,vps.requestCount)
        }
    }

    @Test fun neverClaimCoexistenceOnPartialSuccess() {
        for (ai in listOf(false,true)) for (nas in listOf(false,true))
            for (vpn in listOf(false,true)) for (overlap in listOf(false,true)) {
                assertEquals(ai && nas && vpn && overlap,
                    verdict(Mode.BOTH,ai,nas,overlap,vpn).contains("并发读与分析成功"))
            }
        assertFalse(aiError(IOException("HTTP 401 secret_token")).contains("secret_token"))
    }
}
