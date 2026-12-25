package com.blitzfeng.blitzwatch

import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.core.cloud.Digest
import com.blitzfeng.blitzwatch.data.connection.*
import com.google.gson.JsonParser
import okhttp3.mockwebserver.*
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.ByteString.Companion.toByteString
import java.net.InetAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

internal class PlaybackSite(port: Int = 0) : AutoCloseable {
    private val server = MockWebServer()
    private val token = UUID.randomUUID().toString()
    private val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
    private val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
    private val client = openListClient().newBuilder().proxy(Proxy.NO_PROXY)
        .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
    private val sample = InstrumentationRegistry.getInstrumentation().targetContext.assets
        .open("video-tap.mp4").use { it.readBytes() }

    // 在 mdat 和 moov 之间插入合法空闲盒，样本数据和偏移不变，触发提取器跨段定位。
    private val movie = Buffer().apply {
        val moov = sample.toByteString().indexOf("moov".toByteArray()) - 4
        check(moov > 0)
        write(sample, 0, moov)
        val gap = 384 * 1024
        writeInt(gap).writeUtf8("free").write(ByteArray(gap - 8))
        write(sample, moov, sample.size - moov)
    }.readByteArray()
    val digest = Digest(movie.size.toLong(), movie.toByteString().sha256().hex())
    val paths = CopyOnWriteArrayList<String>()
    val offsets = CopyOnWriteArrayList<Int>()
    @Volatile var leaked = false
    @Volatile var failures = emptyList<Int>()
    @Volatile var delayMs = 0L
    @Volatile var loginExpired = false

    init {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/proxy/api/fs/get" && request.getHeader("Authorization") == token) {
                    if (loginExpired) return MockResponse().setResponseCode(401)
                    val path = JsonParser.parseString(request.body.readUtf8()).asJsonObject.get("path").asString
                    paths += path
                    val url = "/proxy/p/disk$path?sign=sample-${paths.size}"
                    return MockResponse().setHeadersDelay(delayMs, TimeUnit.MILLISECONDS)
                        .setBody("""{"code":200,"data":{"raw_url":"$url","size":${movie.size},"is_dir":false}}""")
                }
                if (request.getHeader("Authorization") != null) leaked = true
                if (paths.none { request.path?.startsWith("/proxy/p/disk$it?sign=") == true }) {
                    return MockResponse().setResponseCode(404)
                }
                val range = request.getHeader("Range")!!.removePrefix("bytes=").split('-')
                val first = range.first().toInt()
                val last = range.last().toInt()
                val code = failures.getOrNull(offsets.size)
                offsets += first
                if (code != null) return MockResponse().setResponseCode(code)
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $first-$last/${movie.size}")
                    .setBody(Buffer().write(movie, first, last - first + 1))
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), port)
    }

    private val saved = SavedConnection(Session(parseSite("https://127.0.0.1:${server.port}/proxy"), 7, token), "demo")
    val scope = saved.scope
    val cloud = CloudConnectionRepository(object : ConnectionStore {
        override fun read() = saved
        override fun write(value: SavedConnection) = error("测试只读")
    }, OpenListApi(client))

    override fun close() {
        server.shutdown()
        check(!leaked)
    }
}
