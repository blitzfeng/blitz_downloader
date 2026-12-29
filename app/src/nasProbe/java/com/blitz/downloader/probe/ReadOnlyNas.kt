package com.blitz.downloader.probe

import com.blitz.downloader.cloud.Account
import com.blitz.downloader.cloud.WebDav
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.Closeable
import java.io.IOException
import java.net.*
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

// 仅改变底层 TCP 连接。OkHttp 继续使用原站点进行 TLS 校验和 SNI。
internal class TunnelSockets(private val port: Int) : SocketFactory() {
    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            if (endpoint !is InetSocketAddress || endpoint.address?.isLoopbackAddress != true ||
                endpoint.port != 5245) throw IOException("拒绝非家庭端点")
            super.connect(InetSocketAddress("127.0.0.1",this@TunnelSockets.port),timeout)
        }
    }
    override fun createSocket(h: String,p: Int): Socket = throw IOException()
    override fun createSocket(h: String,p: Int,l: InetAddress,q: Int): Socket = throw IOException()
    override fun createSocket(h: InetAddress,p: Int): Socket = throw IOException()
    override fun createSocket(h: InetAddress,p: Int,l: InetAddress,q: Int): Socket = throw IOException()
}

internal fun allowed(root: HttpUrl, request: Request): Boolean {
    val u = request.url
    return u.isHttps && u.host == root.host && u.port == 5245 && u.encodedPath.startsWith("/dav/") &&
        u.username.isEmpty() && u.password.isEmpty() && u.query == null && u.fragment == null &&
        request.method in setOf("PROPFIND","HEAD","GET")
}

internal class ReadOnlyNas(account: Account, port: Int, private val guard: () -> Unit, builderBase: OkHttpClient.Builder = OkHttpClient.Builder()) : Closeable {
    val dispatcher = Dispatcher()
    private val pool = ConnectionPool()
    @Volatile var code = 0
    private val root = account.root().also { require(it.encodedPath == "/dav/" && it.port == 5245) }
    @Volatile private var closed = false
    private val builder = builderBase.dispatcher(dispatcher).connectionPool(pool)
        .proxy(Proxy.NO_PROXY).socketFactory(TunnelSockets(port))
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname != root.host) throw UnknownHostException()
                return listOf(InetAddress.getByName("127.0.0.1"))
            }
        })
        .callTimeout(25,TimeUnit.SECONDS)
        .addInterceptor { chain ->
            guard()
            if (closed || !allowed(root,chain.request())) throw IOException()
            code = 0
            chain.proceed(chain.request()).also { code = it.code }
        }
    private val dav = WebDav(account,builder,guard)
    private val http = builder.followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()
    private val auth = Credentials.basic(account.user,account.password,Charsets.UTF_8)

    private fun decode(segment: String) = "https://local.invalid/$segment".toHttpUrl().pathSegments.single()
        .also { require(it.isNotBlank() && it !in setOf(".","..") && it.none { ch -> ch in "/\\%?#" }) }

    fun sample(folder: String): Pair<String,Long> {
        val todo = ArrayDeque<String>()
        todo.add(folder.trim('/').ifBlank { "Collections" })
        repeat(12) {
            val dir = todo.removeFirstOrNull() ?: throw ProbeFailure("找不到视频，请指定含 MP4 的子目录")
            val names = dav.list(dir).mapNotNull { runCatching { decode(it) }.getOrNull() }
            for (name in names.filter { it.endsWith(".mp4",true) }.take(5)) {
                val path = "$dir/$name"
                val size = dav.size(path) ?: continue
                if (size >= 262144L) return path to size
            }
            names.filter { !it.startsWith('.') && it.substringAfterLast('.',"").lowercase() !in
                setOf("jpg","png","json","jpeg","mov","webp","mp4","mkv","txt") }
                .take(12).forEach { todo.add("$dir/$it") }
        }
        throw ProbeFailure("扫描范围内没有 MP4，请指定更具体的目录")
    }

    // 仅验证包支持 4 MiB。流式消费正文，内存使用量不随分段长度增长。
    fun read(file: Pair<String,Long>, offset: Long, length: Int, progress: (Int) -> Unit = {}): Int {
        require(length in 1..4194304 && offset >= 0 && offset <= file.second-length)
        guard()
        check(!closed)
        val end = offset + length - 1
        val request = Request.Builder().url(dav.url(file.first)).header("Authorization",auth)
            .header("Accept-Encoding","identity").header("Range","bytes=$offset-$end").build()
        http.newCall(request).execute().use { response ->
            if (response.code != 206 || response.header("Content-Range") != "bytes $offset-$end/${file.second}")
                throw ProbeFailure("分段范围校验失败 · HTTP ${response.code}")
            val stream = response.body?.byteStream() ?: throw IOException()
            val buf = ByteArray(32768)
            var remaining = length
            while (remaining > 0) {
                guard()
                val n = stream.read(buf,0,minOf(buf.size,remaining))
                if (n <= 0) throw IOException()
                remaining -= n
                progress(n)
            }
            if (stream.read() != -1) throw IOException()
            guard()
            return length
        }
    }

    override fun close() {
        closed = true
        dispatcher.cancelAll()
        pool.evictAll()
    }
}
