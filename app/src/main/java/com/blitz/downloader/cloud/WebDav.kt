package com.blitz.downloader.cloud

import com.blitz.core.cloud.MAX_CATALOG_BYTES
import com.google.gson.JsonParser
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.xml.parsers.SAXParserFactory

internal class Account(val address: String, val user: String, val password: String, val personalId: String? = null) {
    companion object {
        fun personal(site: String, scope: String) =
            Account(HomeBackupRoot.DEDICATED.address(site), "personal", "", scope)
    }

    fun root(): HttpUrl {
        if (personalId == null) require(user.isNotBlank() && ':' !in user && password.isNotEmpty())
        else require(personalId.matches(Regex("[0-9a-f]{64}")) && user == "personal" && password.isEmpty())
        require(!Regex("""(?i)(%2e|%2f|%5c|\\|/\.\.?(/|$))""").containsMatchIn(address))
        val url = address.toHttpUrl()
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        return if (url.encodedPath.endsWith("/")) url else url.newBuilder().addPathSegment("").build()
    }
    fun destination() = if (personalId == null) hash(root().toString() + "\n" + user)
        else hash("personal\n$personalId\n" + root())
}

internal data class RemoteInfo(val size: Long, val strongTag: String?)
internal data class RemoteDigest(val digest: Digest, val strongTag: String?)
internal data class ChecksumStatus(val reason: String? = null, val retrySeconds: Int = 0)
internal data class DiskSpace(val total: Long, val used: Long, val free: Long, val available: Long)

// 仅允许单个强 ETag 与上次完整回读时的响应比对，弱标签不能证明字节未变。
private val strongETag = Regex("\"[!#-~]{1,512}\"")
private fun Response.strongTag() = headers("ETag").singleOrNull()?.takeIf(strongETag::matches)

internal class WebDav(account: Account, builder: OkHttpClient.Builder = OkHttpClient.Builder(),
                      val guard: () -> Unit = {}, private val clock: () -> Long = System::nanoTime,
                      registerPool: (ConnectionPool) -> ConnectionPool = { it }, private val home: Boolean = false) {
    private val root = account.root()
    private val personal = account.personalId != null
    init { require(!personal || home) }
    private val auth = if (personal) "personal" else Credentials.basic(account.user, account.password, Charsets.UTF_8)
    private val http = builder.followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).readTimeout(90, TimeUnit.SECONDS).writeTimeout(90, TimeUnit.SECONDS).build()
    // 三个上传协程分用三个池，元数据和校验复用主池。只在首次使用时创建额外客户端。
    private val uploads = List(UPLOAD_WORKERS) { worker ->
        lazy { if (worker == 0) http else http.newBuilder().connectionPool(registerPool(ConnectionPool())).build() }
    }
    private val directories = ConcurrentHashMap<String,Lazy<Unit>>()
    private var status: ChecksumStatus? = null
    private var retryAt = 0L
    var onChecksumStatus: (ChecksumStatus) -> Unit = {}
    private val endpoint = ".blitz-sha256-v1"

    // 独立探测容量扩展，旧服务不发送认证请求，失败不改变校验模式或重试周期。
    fun storage(library: String): DiskSpace? {
        guard()
        val client = http.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
        return try {
            val probe = Request.Builder().url(url(endpoint)).head().build()
            client.newCall(probe).execute().use {
                if (it.code != 204 || it.header("Blitz-Storage") != "1") return null
            }
            // 仅保存连接、尚未启用备份时没有库编号。只读发现库，避免重做写入测试。
            val selected = library.ifEmpty {
                list("v1", true, client).firstOrNull { safeId.matches(it) }.orEmpty()
            }
            val query = mapOf("op" to "storage", "library" to selected)
            val body = json.toJson(query).toRequestBody("application/json".toMediaType())
            request("POST",endpoint,body,client = client) { response ->
                val raw = response.body!!.source().readByteStringAtMost(4096)
                val obj = JsonParser.parseString(raw).asJsonObject
                fun bytes(name: String): Long {
                    val field = requireNotNull(obj.get(name)).asJsonPrimitive
                    require(field.isNumber)
                    return field.asString.toLong()
                }
                val space = DiskSpace(bytes("totalBytes"), bytes("usedBytes"), bytes("freeBytes"), bytes("availableBytes"))
                space.takeIf { it.total > 0 && it.used in 0..it.total && it.free == it.total - it.used &&
                    it.available in 0..it.free }
            }
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    // 只记录固定阶段、状态码或异常类别。禁止记录异常消息、请求体、账号和响应正文。
    private fun fallback(reason: String): List<Digest?>? {
        val seconds = ((status?.retrySeconds ?: 0)*2).coerceIn(30,300)
        retryAt = clock() + TimeUnit.SECONDS.toNanos(seconds.toLong())
        status = ChecksumStatus(reason,seconds).also(onChecksumStatus)
        return null
    }

    // null 表示扩展不可用，调用方必须用 WebDAV 核验。列表中的 null 表示该路径不存在。
    @Synchronized
    fun hashes(paths: List<String>): List<Digest?>? {
        require(paths.size in 1..32 && paths.distinct().size == paths.size)
        guard()
        if (status?.reason != null && clock() - retryAt < 0) return null
        var stage = "探测"
        return try {
            if (status == null || status?.reason != null) {
                val probe = Request.Builder().url(url(endpoint)).head().build()
                http.newCall(probe).execute().use {
                    if (it.code != 204) return fallback("探测 HTTP ${it.code}")
                    if (it.header("Blitz-Checksum") != "1") return fallback("探测缺少校验标记")
                }
            }
            stage = "批量校验"
            val body = json.toJson(paths).toRequestBody("application/json".toMediaType())
            val allowed = setOf(403,404,405,408,429,500,501,502,503,504)
            request("POST",endpoint,body,allow = allowed) { response ->
                if (!response.isSuccessful) return@request fallback("批量校验 HTTP ${response.code}")
                val raw = response.body!!.source().readByteStringAtMost(32768)
                val rows = json.fromJson(raw,Array<HashRow>::class.java)
                ensure(rows != null && rows.size == paths.size,"校验结果数量不匹配")
                rows.mapIndexed { i,row ->
                    ensure(row.path == paths[i],"校验文件路径不匹配")
                    if (row.size == -1L && row.sha256 == null) null else {
                        ensure(row.size in 1..LIMIT && row.sha256?.matches(Regex("[a-f0-9]{64}")) == true,
                            "校验服务返回了无效的文件摘要")
                        Digest(row.size,checkNotNull(row.sha256))
                    }
                }
            }?.also {
                if (status == null || status?.reason != null) status = ChecksumStatus().also(onChecksumStatus)
            }
        } catch (e: IOException) {
            if (e is javax.net.ssl.SSLException || e is Problem) throw e
            val cause = when (e) {
                is java.net.SocketTimeoutException -> "超时"
                is java.net.UnknownHostException -> "域名解析失败"
                is java.net.ConnectException -> "连接失败"
                is java.net.SocketException -> "连接中断"
                is java.net.ProtocolException -> "协议异常"
                else -> "网络读写失败"
            }
            fallback(stage + cause)
        }
    }

    private data class HashRow(val path: String, val size: Long, val sha256: String?)

    internal fun url(path: String): HttpUrl {
        if (path.isEmpty()) return root
        val b = root.newBuilder()
        for (segment in path.split('/')) {
            require(segment.isNotBlank() && segment !in listOf(".", "..") && segment.none { it in "\\%?#" })
            b.addPathSegment(segment)
        }
        return b.build()
    }

    private fun <T> request(method: String, path: String, body: RequestBody? = null,
                            allow: Set<Int> = emptySet(), client: OkHttpClient = http, read: (Response) -> T): T {
        guard()
        val b = Request.Builder().url(url(path)).header("Authorization", auth).header("Accept-Encoding", "identity")
        if (method == "PROPFIND") b.header("Depth","1")
        if (method == "PUT") b.header("If-None-Match","*")
        client.newCall(b.method(method, body).build()).execute().use { response ->
            if (!response.isSuccessful && response.code !in allow) {
                throw when (response.code) {
                    401 -> Problem(if (personal) "家庭会话失效，请刷新授权后重试" else "账号或密码错误，请重新测试")
                    403 -> Problem(if (personal) "家庭备份权限已变化，请核对设备授权" else "目录无权限，请检查普通账号授权")
                    413 -> Problem("文件超过服务器限制")
                    507 -> Problem("网盘空间不足，请先扩容")
                    408, 429, 500, 502, 503, 504 -> IOException("稍后重试")
                    in 300..399 -> Problem("已拒绝重定向，请核对 HTTPS 目录")
                    else -> Problem("网盘请求失败 HTTP " + response.code)
                }
            }
            return read(response)
        }
    }

    fun list(path: String, optional: Boolean = false): List<String> = list(path, optional, http)

    fun inventory(path: String, requireCollection: Boolean = false): List<DavChild> {
        val xml = """<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/>
            <D:getcontentlength/><D:getlastmodified/></D:prop></D:propfind>"""
        return request("PROPFIND",path,xml.toRequestBody("application/xml; charset=utf-8".toMediaType())) {
            ensure(it.code == 207,"网盘未返回完整的目录属性")
            parseInventory(url(path),it.body!!.source().readByteStringAtMost(8388608), requireCollection)
        }
    }

    private fun list(path: String, optional: Boolean, client: OkHttpClient): List<String> =
        request("PROPFIND", path, ByteArray(0).toRequestBody(), if (optional) setOf(404) else emptySet(), client) { response ->
            if (response.code == 404) return@request emptyList()
            val parent = url(path).encodedPath.trimEnd('/') + "/"
            val children = linkedSetOf<String>()
            val sax = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
            val xml = response.body!!.source().readByteStringAtMost(8388608)
            require("<!" !in xml)
            sax.parse(InputSource(StringReader(xml)), object : DefaultHandler() {
                val value = StringBuilder()
                override fun characters(ch: CharArray, start: Int, length: Int) { value.append(ch, start, length) }
                override fun endElement(uri: String, local: String, qName: String) {
                    if (local == "href") {
                        val href = root.resolve(value.toString().trim())
                        if (href != null && href.encodedPath.startsWith(parent)) {
                            val name = href.encodedPath.removePrefix(parent).trimEnd('/')
                            if (name.isNotEmpty() && '/' !in name) children += name
                        }
                    }
                    value.clear()
                }
            })
            children.toList()
        }

    private fun okio.BufferedSource.readByteStringAtMost(max: Long): String {
        ensure(!request(max + 1), "目录过大")
        return readUtf8()
    }

    fun stat(path: String) = request("HEAD", path, allow = setOf(404)) {
        if (it.code == 404) null else RemoteInfo(it.header("Content-Length")?.toLongOrNull() ?: -1L, it.strongTag())
    }

    fun size(path: String) = stat(path)?.size

    // 手动检查明确允许回读时才调用。区分缺件与网络错误，不用旧 ETag 代替实际校验。
    fun auditDigest(path: String): Digest? = request("GET",path,allow = setOf(404)) {
        if (it.code == 404) null else it.body!!.byteStream().transfer { guard() }
    }

    fun range(path: String, offset: Long, length: Int, total: Long,
              track: (Call?) -> Unit = {}): ByteArray {
        guard()
        require(length in 1..1048576 && offset >= 0 && offset <= total - length)
        val end = offset + length - 1
        val call = http.newCall(Request.Builder().url(url(path)).header("Authorization",auth)
            .header("Accept-Encoding","identity").header("Range","bytes=$offset-$end").build())
        call.timeout().timeout(25,TimeUnit.SECONDS)
        track(call)
        try {
            call.execute().use { result ->
                ensure(result.code == 206 && result.header("Content-Range") == "bytes $offset-$end/$total",
                    "网盘不支持分段读取或视频已变化")
                val body = result.body ?: throw Problem("视频分段为空")
                val source = body.source()
                val data = source.readByteArray(length.toLong())
                ensure(source.exhausted(),"视频分段长度不符")
                guard()
                return data
            }
        } finally { track(null) }
    }

    fun read(path: String, expected: Digest? = null, out: OutputStream? = null, limit: Long = LIMIT) =
        readObject(path,expected,out,limit).digest

    fun readObject(path: String, expected: Digest? = null, out: OutputStream? = null, limit: Long = LIMIT) =
        request("GET", path) {
            val actual = it.body!!.byteStream().transfer(out, expected?.size ?: limit) { guard() }
            ensure(expected == null || actual == expected, "回读校验失败，请检查网盘文件")
            RemoteDigest(actual,it.strongTag())
        }

    fun metadata(path: String, expected: Digest? = null): ByteArray {
        ensure((expected?.size ?: 0) <= MAX_CATALOG_BYTES, "索引过大")
        val bytes = ByteArrayOutputStream()
        read(path, expected, bytes, MAX_CATALOG_BYTES)
        return bytes.toByteArray()
    }

    fun put(path: String, digest: Digest, open: () -> InputStream, tick: (Long) -> Unit = {}): String? {
        upload(path,digest,open,tick = tick)
        if (path.startsWith("v1/")) {
            val result = hashes(listOf(path))
            if (result != null) {
                ensure(result.single() == digest,"服务器校验失败，请检查网盘文件")
                return null
            }
        }
        return readObject(path,digest).strongTag
    }

    // 仅发布队列可拆开上传与校验。PUT 总是带排他条件，成功后还需独立比对摘要。
    fun upload(path: String, digest: Digest, open: () -> InputStream, checkedMissing: Boolean = false,
               worker: Int = 0, tick: (Long) -> Unit = {}) {
        if (home) ensure(path.startsWith("v1/"), "家庭备份仅允许写入已选根下的 v1 目录")
        ensure(digest.size in 1..LIMIT, "文件为空或超过 2 GiB")
        var dir = ""
        for (part in path.split('/').dropLast(1)) {
            dir = if (dir.isBlank()) part else "$dir/$part"
            // 仅同一路径等待同一次 MKCOL。失败的 lazy 不会缓存为成功，后续仍可重试。
            val current = dir
            directories.getOrPut(current) {
                lazy {
                    request("MKCOL", current, ByteArray(0).toRequestBody(), setOf(405)) {}
                }
            }.value
        }
        ensure(checkedMissing || size(path) == null, "远端已有同名对象，已停止写入")
        request("PUT", path, object : RequestBody() {
            override fun contentType() = null
            override fun contentLength() = digest.size
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                val actual = open().use { it.transfer(sink.outputStream(), digest.size) { n -> guard(); tick(n) } }
                ensure(actual == digest, "上传中源文件改变，请重新扫描")
            }
        },client = uploads[worker].value) {}
    }

    // 只读确认所选目录已经存在。全盘模式始终从固定子目录开始，不枚举或创建其父目录。
    fun checkHomeRoot() {
        val mode = HomeBackupRoot.check(root.encodedPath)
        val entries = inventory("", requireCollection = true)
        val outside = setOf("blitzdownloader", "media", "cinema", "collections", "inbox", "documents", ".blitz")
        ensure(entries.none { it.name.lowercase() in outside ||
            it.name.equals("v1", true) && (it.name != "v1" || !it.directory) },
            if (mode == HomeBackupRoot.DEDICATED) "账号可见全盘目录或 v1 目录异常，请核对账号类型和备份目录"
            else "请检查全盘账号下的 /BlitzDownloader 目录和 v1 目录")
    }

    fun libraries() = list("v1", true).filter { safeId.matches(it) }

    fun probe(): List<String> {
        ensure(!home, "家庭账号仅支持只读测试")
        list("")
        val bytes = "Blitz WebDAV v1\n".toByteArray()
        val digest = bytes.inputStream().transfer()
        val path = "blitz-probe-v1.txt"
        if (size(path) == null) put(path, digest, bytes::inputStream) else read(path, digest)
        return libraries()
    }
}
