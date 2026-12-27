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

internal class PlaybackSite(port: Int = 0, sizes: List<Int> = emptyList(), patternWidth: Int? = null) : AutoCloseable {
    private val server = MockWebServer()
    private val token = UUID.randomUUID().toString()
    private val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
    private val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
    val bodies = CopyOnWriteArrayList<Pair<Int, Long>>()
    val sent = CopyOnWriteArrayList<Pair<Int, Long>>()
    private fun index(path: String) = path.substringBefore('?').substringBeforeLast('.').substringAfterLast('-')
        .toIntOrNull(16) ?: 0
    private val client = openListClient().newBuilder().proxy(Proxy.NO_PROXY)
        .eventListener(object : okhttp3.EventListener() {
            override fun responseBodyEnd(call: okhttp3.Call, byteCount: Long) {
                val path = call.request().url.encodedPath
                if ("/p/disk/" in path) bodies += index(path) to byteCount
            }
        })
        .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
    private val sample = InstrumentationRegistry.getInstrumentation().let {
        val source = if (patternWidth == null) it.targetContext.assets.open("video-tap.mp4")
            else it.context.assets.open("pattern-$patternWidth.mp4")
        source.use { stream -> stream.readBytes() }
    }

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
    val clips = sizes.map { size ->
        if (size == 0) sample else if (size == -1) {
            // 只改合成视频容器的时基，3 秒延长为 9 秒，留出真实 TLS 预取窗口。
            val longer = sample.copyOf()
            val buffer = java.nio.ByteBuffer.wrap(longer)
            for (type in listOf("mvhd", "mdhd")) {
                val scale = sample.toByteString().indexOf(type.toByteArray()) + 16
                check(buffer.getInt(scale) == 600)
                buffer.putInt(scale, 200)
            }
            longer
        } else Buffer().apply {
            val moov = sample.toByteString().indexOf("moov".toByteArray()) - 4
            val gap = size - sample.size
            write(sample, 0, moov)
            writeInt(gap).writeUtf8("free").write(ByteArray(gap - 8))
            write(sample, moov, sample.size - moov)
        }.readByteArray()
    }
    val movies = clips.map { Digest(it.size.toLong(), it.toByteString().sha256().hex()) }
    @Volatile var ignoreRange = false
    @Volatile var wrongRange = false
    @Volatile var truncate = false
    @Volatile var slow = -1
    val paths = CopyOnWriteArrayList<String>()
    val offsets = CopyOnWriteArrayList<Int>()
    val ranges = CopyOnWriteArrayList<Pair<Int, IntRange>>()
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
                    val movie = clips.getOrNull(index(path)) ?: movie
                    paths += path
                    val url = "/proxy/p/disk$path?sign=sample-${paths.size}"
                    return MockResponse().setHeadersDelay(delayMs, TimeUnit.MILLISECONDS)
                        .setBody("""{"code":200,"data":{"raw_url":"$url","size":${movie.size},"is_dir":false}}""")
                }
                if (request.getHeader("Authorization") != null) leaked = true
                if (paths.none { request.path?.startsWith("/proxy/p/disk$it?sign=") == true }) {
                    return MockResponse().setResponseCode(404)
                }
                val index = index(request.path!!)
                val movie = clips.getOrNull(index) ?: movie
                val range = request.getHeader("Range")!!.removePrefix("bytes=").split('-')
                val first = range.first().toInt()
                val last = range.last().toInt()
                val code = failures.getOrNull(offsets.size)
                offsets += first
                ranges += index to (first..last)
                if (code != null) return MockResponse().setResponseCode(code)
                if (ignoreRange) return MockResponse().setBody(Buffer().write(movie))
                val length = last - first + 1
                val start = if (wrongRange) first + 1 else first
                sent += index to length.toLong()
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$last/${movie.size}")
                    .setBody(Buffer().write(movie, first, length))
                    .apply {
                        if (truncate) setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                        if (index == slow) throttleBody(64 * 1024, 100, TimeUnit.MILLISECONDS)
                    }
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
