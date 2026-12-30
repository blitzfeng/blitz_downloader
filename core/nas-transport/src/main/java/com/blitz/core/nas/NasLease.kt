package com.blitz.core.nas

import okhttp3.*
import java.io.Closeable
import java.io.IOException
import java.net.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

enum class NasUse { WEBDAV, OPENLIST }
enum class NasRoute { LAN, P2P }
enum class NasError(val hint: String) {
    UNCONFIGURED("请先配置家庭站点"),
    STORAGE("家庭配置无法读取或保存，请清除后重新配置"),
    TARGET("已拒绝不符合家庭站点或业务范围的请求"),
    WIFI_REQUIRED("无法确认仅使用 Wi-Fi，请切换网络后重试"),
    NETWORK_CHANGED("网络已切换，请重新连接家庭站点"),
    CLOSED("家庭连接已关闭"),
    OFFLINE("当前无可用网络"),
    LAN("局域网站点不可用，请检查地址或启用组网"),
    CERTIFICATE("家庭站点证书校验失败，请检查域名和证书"),
    PROBE("未通过家庭站点 HTTPS 检查，请核对站点与服务状态"),
    NATIVE("此安装包或设备不支持 EasyTier，请使用 ARM64 组网版本或连接家庭 Wi-Fi"),
    POLICY("系统拒绝移动网络选网，请检查 VPN 策略或关闭指定移动网络"),
    MOBILE("未找到可用的移动网络，请检查当前网络"),
    STARTUP("EasyTier 在本机启动失败"),
    JOIN("协调节点未连通，请核对组网配置和 UDP 分流后重试"),
    DIRECT("家庭 P2P 未建立或已断开，请检查家庭节点和网络后重试"),
    QUIC("未确认家庭 QUIC 代理，请检查家庭节点后重试"),
    TUNNEL("组网失败，请检查组网配置后重试"),
}

class NasFailure(val reason: NasError) : IOException(reason.hint) {
    internal var joinDiagnostics: JoinDiagnostics? = null
}

internal class NasSockets(private val destination: InetSocketAddress, private val expectedPort: Int) : SocketFactory() {
    init { require(expectedPort == 5245 || expectedPort == 5246) }
    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            if (endpoint !is InetSocketAddress || endpoint.address != LOOPBACK || endpoint.port != expectedPort)
                throw NasFailure(NasError.TARGET)
            super.connect(destination, timeout)
        }
    }
    override fun createSocket(h: String, p: Int): Socket = throw NasFailure(NasError.TARGET)
    override fun createSocket(h: String, p: Int, l: InetAddress, q: Int): Socket = throw NasFailure(NasError.TARGET)
    override fun createSocket(h: InetAddress, p: Int): Socket = throw NasFailure(NasError.TARGET)
    override fun createSocket(h: InetAddress, p: Int, l: InetAddress, q: Int): Socket = throw NasFailure(NasError.TARGET)
}

internal val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
internal const val PUBLIC_PATH = "/api/public/settings"
internal const val FULL_DISK_BACKUP = "/dav/BlitzDownloader/"

internal const val MAX_PLAYLIST_BYTES = 4L shl 20
private val playlistPath = Regex("/watch-api/v1/libraries/[A-Za-z0-9_-]{1,80}/(access|snapshot|changes|operations)")
private val playlistCursor = Regex("generation=[A-Za-z0-9_-]{1,80}&after=[0-9]{1,19}&limit=[1-9][0-9]{0,2}")

internal fun playlistRequest(req: Request): Boolean {
    val query = req.url.encodedQuery
    return when (playlistPath.matchEntire(req.url.encodedPath)?.groupValues?.get(1)) {
        "access", "snapshot" -> req.method == "GET" && query == null
        "changes" -> req.method == "GET" && query != null && playlistCursor.matches(query)
        "operations" -> req.method == "POST" && query == null && req.body?.let {
            !it.isOneShot() && !it.isDuplex() && it.contentLength() in 1..MAX_PLAYLIST_BYTES &&
                it.contentType()?.let { type -> type.type == "application" && type.subtype == "json" } == true
        } == true
        else -> false
    }
}

internal fun allowed(site: HttpUrl, use: NasUse?, req: Request, personalWatch: Boolean = false): Boolean {
    val url = req.url
    val path = url.encodedPath
    if (!url.isHttps || url.host != site.host || url.port != site.port || url.username.isNotEmpty() ||
        url.password.isNotEmpty() || url.fragment != null || "//" in path ||
        req.headers("Host").any { !it.equals("${site.host}:${site.port}", true) } ||
        req.header("Proxy-Authorization") != null || req.header("Cookie") != null ||
        url.pathSegments.any { part -> part.any { it.isISOControl() || it in "/\\%?#" } }) return false
    return when (use) {
        null -> req.method == "GET" && path == PUBLIC_PATH && url.query == null && req.header("Authorization") == null
        NasUse.WEBDAV -> {
            // 同站点共用连接池，按每次申请的账号根分别限制请求。仅允许 v1 发布和校验。
            val root = when (site.encodedPath) {
                "/", "/dav/" -> "/dav/"
                FULL_DISK_BACKUP -> FULL_DISK_BACKUP
                else -> return false
            }
            if (!path.startsWith(root) || url.query != null) return false
            val relative = path.removePrefix(root)
            val version = relative == "v1" || relative.startsWith("v1/")
            when (req.method) {
                "PROPFIND", "GET" -> relative.isEmpty() || version
                "HEAD" -> version || relative == ".blitz-sha256-v1"
                "MKCOL" -> version
                "PUT" -> relative.startsWith("v1/") && !relative.endsWith('/')
                "POST" -> relative == ".blitz-sha256-v1"
                else -> false
            }
        }
        NasUse.OPENLIST -> when (path) {
            "/api/me" -> req.method == "GET" && url.query == null
            "/api/auth/login", "/api/fs/list", "/api/fs/get" -> req.method == "POST" && url.query == null
            else -> (personalWatch && playlistRequest(req)) || req.method == "GET" && (path.startsWith("/p/") || path.startsWith("/d/")) &&
                req.header("Authorization") == null && !url.queryParameterValues("sign").singleOrNull().isNullOrBlank()
        }
    }
}

private class Transmission {
    val sent = AtomicBoolean(false)
}

// 同一代复用同一 DNS、SocketFactory 和 TLS 上下文，避免只共享池却不能复用实际连接。
internal fun OkHttpClient.Builder.mappedTo(site: HttpUrl, target: InetSocketAddress): OkHttpClient.Builder {
    return proxy(Proxy.NO_PROXY).socketFactory(NasSockets(target, site.port))
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname != site.host) throw UnknownHostException()
                return listOf(LOOPBACK)
            }
        })
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
}

internal fun OkHttpClient.Builder.forHome(
    site: HttpUrl, use: NasUse?, target: InetSocketAddress, guard: () -> Unit,
) = mappedTo(site, target).restrict(site, use, guard)

private fun OkHttpClient.Builder.restrict(
    site: HttpUrl, use: NasUse?, guard: () -> Unit, personalWatch: Boolean = false,
): OkHttpClient.Builder {
    val checkRequest = Interceptor { chain ->
        if (!allowed(site, use, chain.request(), personalWatch)) throw NasFailure(NasError.TARGET)
        guard()
        if (chain.connection() == null) {
            chain.proceed(chain.request().newBuilder().tag(Transmission::class.java, Transmission()).build())
        } else {
            // 某些 503/421 响应可能触发 OkHttp 内部重试。每个显式调用仅允许一次上行。
            if (chain.request().tag(Transmission::class.java)?.sent?.compareAndSet(false, true) != true)
                throw IOException("家庭请求未自动重试，请核对远端结果")
            chain.proceed(chain.request())
        }
    }
    return addInterceptor(checkRequest).addNetworkInterceptor(checkRequest)
}

// 同一代可共用底层连接池。每次借用分别登记请求和附加上传池，释放只取消当前使用者。
class NasLease internal constructor(
    val route: NasRoute,
    site: HttpUrl, use: NasUse, base: OkHttpClient,
    private val check: () -> Unit, private val onClose: (NasLease) -> Unit,
    auth: Interceptor? = null, watch: Boolean = false,
) : Closeable {
    @Volatile private var stopped: NasError? = null
    private val pools = mutableSetOf<ConnectionPool>()
    private val calls = mutableSetOf<Call>()

    val client: OkHttpClient = base.newBuilder().restrict(site, use, ::guard, personalWatch = watch && auth != null)
        .apply { if (auth != null) addNetworkInterceptor(auth) }
        .dispatcher(Dispatcher())
        .eventListener(object : EventListener() {
            override fun callStart(call: Call) = synchronized(calls) {
                if (stopped == null) calls.add(call) else call.cancel()
                Unit
            }
            override fun callEnd(call: Call) { synchronized(calls) { calls.remove(call) } }
            override fun callFailed(call: Call, ioe: IOException) = callEnd(call)
        }).build()

    fun guard() {
        stopped?.let { throw NasFailure(it) }
        check()
    }

    fun register(pool: ConnectionPool): ConnectionPool = synchronized(calls) {
        stopped?.let { throw NasFailure(it) }
        pools += pool
        pool
    }

    internal fun stop(error: NasError) {
        val active = synchronized(calls) {
            if (stopped != null) return
            stopped = error
            calls.toList()
        }
        active.forEach(Call::cancel)
        pools.forEach(ConnectionPool::evictAll)
        onClose(this)
    }

    override fun close() = stop(NasError.CLOSED)
}
