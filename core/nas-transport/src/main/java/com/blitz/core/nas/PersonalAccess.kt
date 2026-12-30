package com.blitz.core.nas

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.ForwardingSink
import okio.buffer
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import java.io.IOException
import javax.net.ssl.SSLException

class PersonalFailure(val hint: String, val retryable: Boolean = false) : IOException(hint)

internal inline fun <T> accountRequest(block: () -> T): T = try {
    block()
} catch (e: PersonalFailure) {
    throw e
} catch (e: java.util.concurrent.CancellationException) {
    throw e
} catch (_: SSLException) {
    throw PersonalFailure("站点证书或安全连接校验失败，请核对域名与系统时间。", true)
} catch (_: IOException) {
    throw PersonalFailure("暂时无法连接账号或家庭服务，请检查网络后重试。", true)
} catch (_: Exception) {
    throw PersonalFailure("无法验证账号配置或本机密钥，请核对站点后重新登录。")
}

private const val GATEWAY = "/nas-access/v1"

internal fun InstallationKeys.post(
    http: OkHttpClient, url: HttpUrl, data: JSONObject, auth: String = "",
): JSONObject = accountRequest {
    val bytes = data.toString().toByteArray()
    val request = Request.Builder().url(url).post(bytes.toRequestBody("application/json".toMediaType())).build()
    http.newCall(signed(request, auth, bytes)).execute().use { response ->
        val doc = response.peekBody(65537).bytes()
        require(doc.size <= 65536)
        if (response.code != 200) {
            val code = runCatching { JSONObject(doc.decodeToString()).optString("code") }.getOrNull()
            val message = when {
                code == "not_bound" -> "该 VPS 账号未获家庭授权，可继续使用原网盘入口。"
                code == "revoked" -> "本机已被撤销，请联系家庭所有者。"
                code == "readonly_required" || code == "owner_required" -> "请使用指定的家庭所有者账号或已绑定的只读账号。"
                code == "upgrade_required" -> "请更新应用以使用家庭所有者账号。"
                code == "reauth_required" -> "请先重新登录家庭所有者账号，再修改设备权限。"
                code == "self_revoke" -> "请在另一台设备上登录所有者账号后撤销本机。"
                code == "quota" || code == "pool_full" -> "设备数或家庭地址已满，请先由所有者在应用内撤销旧设备。"
                response.code == 404 -> "未找到账号服务或设备，请核对站点前缀和部署状态。"
                response.code == 429 -> "请求过于频繁，请稍后重试。"
                response.code == 401 || response.code == 403 -> "身份或授权验证失败，请核对登录信息与系统时间。"
                response.code == 409 -> "配置版本冲突，请重新获取授权。"
                else -> "服务暂不可用，请核对站点与部署状态。"
            }
            throw PersonalFailure(message, response.code >= 500 || response.code in listOf(409,429))
        }
        JSONObject(doc.decodeToString())
    }
}

internal fun HttpUrl.control(route: String): HttpUrl = newBuilder().addPathSegments("nas-api/v1/$route").build()

class PersonalIdentity internal constructor(internal val record: JSONObject, internal val keys: InstallationKeys) {
    val vps = personalSite(record.getString("vps"))
    val accountId = record.getLong("accountId")
    val site = siteAddress(record.getString("site"), personal = true)
    val homeId = record.getString("homeId")
    internal val vpsToken = record.getString("vpsToken")
    val owner = record.optBoolean("owner", false)
    val playbackToken: String? get() = vpsToken.takeUnless { owner || it.startsWith("nas1.") }
    val fingerprint = keys.fingerprint
    val ready = record.getString("state") == "ready"
    val backup = ready && record.getBoolean("backup")
    internal val revision = record.getLong("revision")
    internal val device = record.getString("device")
    internal val until = record.optLong("until")
    internal val address = record.getInt("address")
    val scope = listOf(vps, accountId, homeId, site, "/BlitzDownloader").joinToString("\u0000")
        .encodeUtf8().sha256().hex()

    init {
        require(accountId > 0 && address in 11..254 && device.isNotBlank() && revision >= 0)
        require(homeId.isNotBlank() && vpsToken.isNotBlank() && vpsToken.length <= 4096)
        require(fingerprint == record.getString("fingerprint"))
    }

    internal val profile = record.optJSONObject("network")?.let {
        val fields = setOf("name", "peer", "subnet")
        val pin = if (it.has("peerKey")) it.getString("peerKey") else null
        require(it.keys().asSequence().toSet() == if (pin == null) fields else fields + "peerKey")
        EasyTierProfile.device(it.getString("name"), keys.unwrap(record.getString("box")),
            it.getString("peer"), it.getString("subnet"), site.port, pin, vps.host)
    }
    val p2p get() = ready && profile != null && until > seconds() &&
        BuildConfig.EASYTIER_PACKAGED && android.os.Build.SUPPORTED_ABIS.contains("arm64-v8a")

    internal fun fetch(http: OkHttpClient): Pair<PersonalIdentity, String?> = accountRequest {
        val data = keys.post(http, vps.control("devices/current/config"),
            JSONObject().put("device", device).put("homeId", homeId).put("revision", revision)
                .put("pinnedWss", true), vpsToken)
        val next = data.getLong("revision")
        require(next >= revision && next > 0 && !data.has("network_secret") && !data.has("networkSecret"))
        val copy = JSONObject(record.toString()).put("revision", next).put("state", data.getString("state"))
        for (field in listOf("network", "box", "backup", "until")) copy.remove(field)
        if (data.getString("state") == "pending") return@accountRequest PersonalIdentity(copy, keys) to null
        require(data.optBoolean("owner", false) == owner)
        require(data.getString("state") == "ready" && data.getString("device") == device &&
            data.getLong("accountId") == accountId && data.getString("homeId") == homeId &&
            siteAddress(data.getString("site"), personal = true) == site && data.getInt("address") == address)
        require(next != revision || !ready || data.getBoolean("backup") == backup)
        if (!data.isNull("network")) {
            require(data.getLong("until") > seconds())
            for (field in listOf("network", "box", "until")) copy.put(field, data.get(field))
        }
        copy.put("backup", data.getBoolean("backup"))
        PersonalIdentity(copy, keys) to data.getString("ticket").also { require(it.isNotBlank()) }
    }
}

internal fun gatewayRequest(req: Request): Request {
    val path = req.url.encodedPath
    if (path == "/api/auth/login" || path.startsWith("/p/")) throw NasFailure(NasError.TARGET)
    return req.newBuilder().removeHeader("Authorization")
        .url(req.url.newBuilder().encodedPath(GATEWAY + path).build()).build()
}

// 仅列表编辑需对正文签名。冻结一次后发送同一份内容，不读取媒体流、WebDAV 上传或其他接口的请求体。
internal fun playlistProofBody(req: Request): ByteArray? {
    if (req.method != "POST" || !req.url.encodedPath.startsWith("/watch-api/")) return null
    if (!playlistRequest(req)) throw NasFailure(NasError.TARGET)
    val body = requireNotNull(req.body)
    val bytes = Buffer()
    val sink = object : ForwardingSink(bytes) {
        override fun write(source: Buffer, byteCount: Long) {
            if (byteCount > MAX_PLAYLIST_BYTES - bytes.size) throw NasFailure(NasError.TARGET)
            super.write(source, byteCount)
        }
    }
    sink.buffer().use { body.writeTo(it) }
    if (bytes.size != body.contentLength()) throw NasFailure(NasError.TARGET)
    return bytes.readByteArray()
}

// 每次只把家庭短会话附在已通过 NasLease 目标、方法及路径检查的请求上。
internal class PersonalAccess(
    val identity: PersonalIdentity, private val vps: OkHttpClient, private val valid: () -> Boolean,
) {
    val binding = identity.device + ":" + identity.revision + ":" + identity.until + ":" + identity.scope
    val config = HomeConfig(identity.site, identity.profile, identity.p2p, false, identity.address)
    private var session = ""
    private var expiry = 0L
    private var connection: OkHttpClient? = null

    fun checkActive() {
        if (config.allowP2p && identity.until <= seconds()) throw PersonalFailure("组网凭据已到期，请刷新家庭授权。", true)
        if (!valid()) throw PersonalFailure("本机账号已变更，请重新连接。")
    }

    @Synchronized private fun authorize(base: OkHttpClient): String = accountRequest {
        checkActive()
        if (expiry <= seconds() + 10) {
            val (updated, ticket) = identity.fetch(vps)
            if (ticket == null || updated.revision != identity.revision || updated.backup != identity.backup)
                throw PersonalFailure("家庭授权已变化，请刷新家庭授权。", true)
            checkActive()
            val result = identity.keys.post(base, identity.site.resolve("$GATEWAY/session")!!,
                JSONObject().put("ticket", ticket))
            checkActive()
            val expires = result.getLong("expires")
            val value = result.getString("session")
            require(expires > seconds() && value.isNotEmpty())
            session = value
            expiry = expires
        }
        connection = base
        session
    }

    @Synchronized fun endSession() {
        val http = connection ?: return
        if (expiry > seconds()) runCatching {
            identity.keys.post(http.newBuilder().callTimeout(3, java.util.concurrent.TimeUnit.SECONDS).build(),
                identity.site.resolve("$GATEWAY/logout")!!, JSONObject(), session)
        }
        expiry = 0
        session = ""
        connection = null
    }

    fun interceptor(base: OkHttpClient) = Interceptor { chain ->
        val original = chain.request()
        val bytes = playlistProofBody(original)
        val req = gatewayRequest(if (bytes == null) original else
            original.newBuilder().post(bytes.toRequestBody(original.body?.contentType())).build())
        val auth = authorize(base)
        val signed = accountRequest { identity.keys.signed(req, auth, bytes ?: byteArrayOf()) }
        checkActive()
        if (chain.call().isCanceled()) throw IOException("家庭访问已取消")
        val result = chain.proceed(signed)
        if (result.code in listOf(401,403)) synchronized(this) {
            if (auth == session) expiry = 0
        }
        result
    }
}
