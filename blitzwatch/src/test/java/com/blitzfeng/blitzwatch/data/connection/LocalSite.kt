package com.blitzfeng.blitzwatch.data.connection

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import java.net.InetAddress
import java.util.UUID

internal open class LocalSite {
    val server = MockWebServer()
    private val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    private val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
    val client = openListClient().newBuilder()
        .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
        })
        .proxy(java.net.Proxy.NO_PROXY)
        .build()
    val api = OpenListApi(client)
    val site get() = parseSite("https://localhost:${server.port}/mount/path")
    val secret = UUID.randomUUID().toString()
    val session get() = Session(site, 42, secret)

    @Before fun start() {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), false)
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After fun stop() = server.shutdown()

    fun ok(data: String) = server.enqueue(MockResponse().setBody("""{"code":200,"data":$data}"""))
    fun error(code: Int) = server.enqueue(MockResponse().setBody("""{"code":$code,"message":"$secret"}"""))
    fun token() = ok("""{"token":"$secret"}""")
    fun identity(id: Int = 42) = ok("""{"role":0,"disabled":false,"id":$id,"permission":0}""")

    fun rejects(problem: Problem, action: suspend () -> Any?) {
        try {
            runBlocking { action() }
            throw AssertionError("应当拒绝 $problem")
        } catch (e: ConnectionFailure) {
            assertEquals(problem, e.problem)
            assertEquals(problem.name, e.message)
            assertNull(e.cause)
        }
    }
}
