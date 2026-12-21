package com.blitz.downloader.cloud

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import okhttp3.tls.*
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

// Windows 的 localhost 可能优先解析为 ::1，显式让测试端和服务端使用同一回环地址。
internal const val TEST_LOOPBACK = "127.0.0.1"

internal fun MockWebServer.startDav(): String {
    start(InetAddress.getByName(TEST_LOOPBACK), 0)
    return "https://$TEST_LOOPBACK:$port/dav/"
}

class CloudProtocolTest {
    @Test fun localRecoveryIdsAreNotLogFileTokens() {
        val redact = com.blitz.downloader.llm.AiAnalysisLogFormatter::redactSecrets
        val local = com.blitz.downloader.data.localFileId("Download/bDouyin/videos/example.mp4")
        assertNotEquals(local,redact(local))
        assertEquals(local,checkedWorkId(local,true,1,redact))
        assertEquals("12345",checkedWorkId("12345",false,1,redact))
        assertThrows(Problem::class.java) { checkedWorkId(local,false,1,redact) }
        for (bad in listOf(local.dropLast(1),local+"a",local.dropLast(1)+"z","file-example","sk-example",
            "/sdcard/private.jpg","local-file-","")) {
            val failure = assertThrows(Problem::class.java) { checkedWorkId(bad,true,42,redact) }
            assertTrue("42" in failure.reason)
            if (bad.isNotEmpty()) assertFalse(bad in failure.reason)
        }
    }

    private val samples = File("../docs/cloud-v1")
    private fun sample(name: String) = File(samples,"$name.json").readText()
    @Test fun fixturesAndBoundaries() {
        val c = json.fromJson(sample("commit"),Commit::class.java)
        val catalog = json.fromJson(sample("catalog"),Catalog::class.java)
        val map = json.fromJson(sample("restore-plain"),RestoreMap::class.java)
        c.check()
        catalog.check()
        map.check(c,catalog)
        assertEquals(c.catalog.digest,sample("catalog").byteInputStream().transfer())
        assertThrows(Exception::class.java) { c.copy(schemaVersion = 2).check() }
        assertThrows(Exception::class.java) { catalog.copy(schemaVersion = 2).check() }
        val item = catalog.items.first()
        assertThrows(Exception::class.java) { item.copy(members = item.members + item.members.last()).check() }
        assertThrows(Exception::class.java) { item.members.first().copy(path = "../a.jpg").check() }
        assertThrows(Exception::class.java) { map.copy(schemaVersion = 99).check(c,catalog) }
        assertThrows(Exception::class.java) { map.copy(mappings = map.mappings + map.mappings).check(c,catalog) }
        assertThrows(Exception::class.java) { c.copy(catalog = c.catalog.copy(path = "../catalog.json")).check() }
        val version = Version(c,catalog)
        assertThrows(Problem::class.java) { History(listOf("a","b"),listOf(version,version)).writable() }
    }

    @Test fun authenticatedStreamIsPortable() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val key = RecoveryKey.generate()
            val source = File(dir,"plain").apply { writeBytes(ByteArray(180000) { it.toByte() }) }
            val encrypted = File(dir,"encrypted")
            val restored = File(dir,"restored")
            val aad = "v1/demo/versions/a/database.enc"
            key.encrypt(source,encrypted,aad)
            RecoveryKey.parse(key.export()).decrypt(encrypted,restored,aad)
            assertEquals(source.digest(),restored.digest())
            assertThrows(Problem::class.java) { RecoveryKey.generate().decrypt(encrypted,restored,aad) }
            assertThrows(Problem::class.java) { key.decrypt(encrypted,restored,aad.replace("/a/","/b/")) }
            encrypted.writeBytes(encrypted.readBytes().dropLast(1).toByteArray())
            assertThrows(Problem::class.java) { key.decrypt(encrypted,restored,aad) }
            assertFalse(restored.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun conditionsAndRetryLimit() {
        assertFalse(canTransfer(true,false,false,true))
        assertFalse(canTransfer(false,true,true,false))
        assertTrue(canTransfer(false,false,false,false))
        assertTrue(canTransfer(true,true,true,true))
        assertTrue(retryable(java.io.IOException(),3))
        assertFalse(retryable(java.io.IOException(),4))
        assertFalse(retryable(java.io.IOException("ENOSPC"),0))
        assertFalse(retryable(Problem("401"),0))
    }

    @Test fun checksumFallbackReprobesWithoutRestartingTheTask() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName(TEST_LOOPBACK).build()
        val server = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val client = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        MockWebServer().use { s ->
            s.useHttps(server.sslSocketFactory(),false)
            var time = 0L
            val account = Account(s.startDav(),"user","fixture-only")
            val dav = WebDav(account,OkHttpClient.Builder().sslSocketFactory(client.sslSocketFactory(),client.trustManager),
                clock = { time * 1_000_000_000L })
            val states = mutableListOf<ChecksumStatus>()
            dav.onChecksumStatus = { states.add(it) }
            val paths = listOf("v1/demo/versions/demo/catalog.json")
            fun advertise() = s.enqueue(MockResponse().setResponseCode(204).addHeader("Blitz-Checksum","1"))
            advertise()
            s.enqueue(MockResponse().setResponseCode(403).setBody("private"))
            assertNull(dav.hashes(paths))
            assertEquals(ChecksumStatus("批量校验 HTTP 403",30),states.single())
            val head = checkNotNull(s.takeRequest(5, TimeUnit.SECONDS)) { "未收到校验探测" }
            assertEquals("/dav/.blitz-sha256-v1",head.path)
            assertNull(head.getHeader("Authorization"))
            assertNotNull(s.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))
            time = 29
            assertNull(dav.hashes(paths))
            assertEquals(2,s.requestCount)
            time = 30
            s.enqueue(MockResponse().setResponseCode(503))
            assertNull(dav.hashes(paths))
            assertEquals(ChecksumStatus("探测 HTTP 503",60),states.last())
            time = 90
            advertise()
            val digest = "data".byteInputStream().transfer()
            s.enqueue(MockResponse().setBody(json.toJson(listOf(Ref(paths.single(),digest.size,digest.sha256)))))
            assertEquals(listOf(digest),dav.hashes(paths))
            assertEquals(ChecksumStatus(),states.last())
            s.enqueue(MockResponse().setResponseCode(503))
            assertNull(dav.hashes(paths))
            assertEquals(ChecksumStatus("批量校验 HTTP 503",30),states.last())
            time = 120
            advertise()
            s.enqueue(MockResponse().setBody("[]"))
            assertThrows(Problem::class.java) { dav.hashes(paths) }
            assertEquals(4,states.size)
        }
    }

    @Test fun isolatedTlsAndErrors() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName(TEST_LOOPBACK).build()
        val server = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val client = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        MockWebServer().use { s ->
            s.useHttps(server.sslSocketFactory(),false)
            val account = Account(s.startDav(),"user","fixture-only")
            val dav = WebDav(account,OkHttpClient.Builder().sslSocketFactory(client.sslSocketFactory(),client.trustManager))
            assertThrows(SSLException::class.java) { WebDav(account).size("a") }
            assertThrows(Exception::class.java) { Account("http://example.org/","a","b").root() }
            assertThrows(Exception::class.java) { dav.url("../file") }
            assertTrue(dav.url("名字 a").encodedPath.endsWith("%E5%90%8D%E5%AD%97%20a"))
            listOf(302,401,403,413,507,429).forEach { code ->
                s.enqueue(MockResponse().setResponseCode(code).addHeader("Location","https://example.invalid/secret"))
                val e = assertThrows(java.io.IOException::class.java) { dav.size("a") }
                assertFalse(e.display().contains("secret") || e.display().contains("fixture-only"))
                val r = s.takeRequest(5, TimeUnit.SECONDS) ?: throw AssertionError("回环服务未收到请求", e)
                assertNull(r.getHeader("Cookie"))
                assertNull(r.getHeader("X-Api-Key"))
                assertNotNull(r.getHeader("Authorization"))
            }
            for (content in listOf("abc","abcx")) {
                s.enqueue(MockResponse().setBody(content))
                assertThrows(Problem::class.java) { dav.read("a","abcd".byteInputStream().transfer()) }
            }
            assertThrows(Problem::class.java) { dav.put("file",Digest(LIMIT+1,""),{ error("不能打开") }) }
        }
    }
}
