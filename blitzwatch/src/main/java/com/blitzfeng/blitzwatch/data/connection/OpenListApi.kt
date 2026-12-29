package com.blitzfeng.blitzwatch.data.connection

import com.blitz.core.cloud.Member
import com.blitz.core.cloud.safeId
import com.blitzfeng.blitzwatch.data.library.Cover
import com.blitzfeng.blitzwatch.data.library.HomeRevision
import com.blitzfeng.blitzwatch.data.library.Asset
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.toByteString
import java.io.InputStreamReader

// OpenList internal/model/user.go 中的查看隐藏、免密访问、WebDAV/FTP 读取和压缩包读取。
private const val READ_BITS = 1L or 2L or 256L or 1024L or 4096L
private const val API_LIMIT = 1024L * 1024

internal class Session(val site: HttpUrl, val accountId: Long, val token: String)

internal class OpenListApi(internal val http: OkHttpClient) {
    suspend fun login(site: HttpUrl, username: String, password: String): Session {
        if (username.isBlank() || password.isEmpty()) fail(Problem.LOGIN)
        val data = api(site, "auth/login", null, JsonObject().apply {
            addProperty("username", username)
            addProperty("password", password)
        })
        val token = data.string("token")
        if (!validToken(token)) fail(Problem.LOGIN)
        return identify(site, token)
    }

    suspend fun recheck(session: Session): Session {
        val checked = identify(session.site, session.token)
        if (checked.accountId != session.accountId) fail(Problem.EXPIRED)
        return checked
    }

    private suspend fun identify(site: HttpUrl, token: String): Session {
        val me = api(site, "me", token, null)
        val id = me.integer("id") ?: fail(Problem.ACCOUNT)
        val permission = me.integer("permission") ?: fail(Problem.ACCOUNT)
        if (id <= 0 || me.integer("role") != 0L || me.boolean("disabled") != false ||
            permission and READ_BITS.inv() != 0L
        ) fail(Problem.ACCOUNT)
        return Session(site, id, token)
    }

    suspend fun list(session: Session, path: String, page: Int): JsonObject =
        api(session.site, "fs/list", session.token, JsonObject().apply {
            addProperty("path", path)
            addProperty("page", page)
            addProperty("per_page", 200)
            // OpenList 强制刷新目录缓存需要写权限，播放账号只列目录。
            addProperty("refresh", false)
        })

    suspend fun file(session: Session, path: String, limit: Long): ByteArray {
        checkPublicResource(path)
        return download(session, path, limit)
    }

    // 封面入口不扩展标记与索引的白名单，沿用 v1 摘要分目录与图片后缀检查。
    suspend fun cover(session: Session, libraryId: String, cover: Cover): ByteArray {
        cover.validate()
        if (!safeId.matches(libraryId)) fail(Problem.SIGNATURE)
        val bytes = download(session, "/v1/$libraryId/${cover.path}", cover.size)
        if (!cover.matches(bytes)) fail(Problem.DAMAGED)
        return bytes
    }

    suspend fun video(session: Session, revision: HomeRevision, asset: Asset): VideoLink {
        val scope = revision.scope
        if (scope.site != session.site.toString() || scope.accountId != session.accountId ||
            session.accountId <= 0 || !validToken(session.token)) fail(Problem.UNLOCK)
        if (!safeId.matches(scope.libraryId)) fail(Problem.SIGNATURE)
        asset.checkCloudVideo(revision)
        val path = "/v1/${scope.libraryId}/${asset.path}"
        val data = api(session.site, "fs/get", session.token, JsonObject().apply { addProperty("path", path) })
        if (data.boolean("is_dir") != false || data.integer("size") != asset.size ||
            data.has("name") && data.string("name") != path.substringAfterLast('/')) fail(Problem.DAMAGED)
        val url = session.site.signedFile(data.string("raw_url"), path)
        return VideoLink(http, url, asset.size)
    }

    // 家庭盘不允许在 /p/ 或 /d/ 与指定路径之间插入额外目录。
    suspend fun homeLink(session: Session, path: String, expectedSize: Long? = null): HttpUrl {
        val data = api(session.site, "fs/get", session.token, JsonObject().apply { addProperty("path", path) })
        if (data.boolean("is_dir") != false || expectedSize != null && data.integer("size") != expectedSize ||
            data.has("name") && data.string("name") != path.substringAfterLast('/')) fail(Problem.DAMAGED)
        return session.site.signedFile(data.string("raw_url"), path).also {
            if (it.pathSegments.drop(1) != path.removePrefix("/").split('/')) fail(Problem.SIGNATURE)
        }
    }

    private suspend fun download(session: Session, path: String, limit: Long): ByteArray {
        repeat(2) { attempt ->
            val data = api(session.site, "fs/get", session.token, JsonObject().apply { addProperty("path", path) })
            if (data.boolean("is_dir") != false) fail(Problem.SIGNATURE)
            val url = session.site.signedFile(data.string("raw_url"), path)
            try {
                return http.read(Request.Builder().url(url).build(), limit, file = true)
            } catch (e: ConnectionFailure) {
                if (e.problem != Problem.SIGN_EXPIRED || attempt != 0) throw e
            }
        }
        fail(Problem.SIGN_EXPIRED)
    }

    private suspend fun api(site: HttpUrl, endpoint: String, token: String?, body: JsonObject?): JsonObject {
        val request = Request.Builder().url(requireNotNull(site.resolve("api/$endpoint"))).apply {
            if (body != null) post(body.toString().toRequestBody("application/json".toMediaType()))
            if (token != null) header("Authorization", token)
        }.build()
        val result = parseResponse(http.read(request, API_LIMIT, login = token == null))
        val code = result.integer("code") ?: fail(Problem.RESPONSE)
        if (code == 200L) return result.get("data") as? JsonObject ?: fail(Problem.RESPONSE)
        val message = (result.get("message") as? JsonPrimitive)?.asString.orEmpty().lowercase()
        fail(when {
            code == 429L -> Problem.NETWORK
            token == null -> Problem.LOGIN
            code == 401L || "token" in message || "unauthorized" in message -> Problem.EXPIRED
            code == 403L || "permission denied" in message || "access denied" in message -> Problem.DENIED
            code == 404L || "object not found" in message || "file not found" in message -> Problem.MISSING
            endpoint == "fs/get" && (code == 408L || code in 500L..599L) -> Problem.NETWORK
            else -> Problem.RESPONSE
        })
    }
}

internal fun validToken(value: String) = value.length in 1..8192 && value.all { it in '!'..'~' }

internal fun Asset.checkCloudVideo(revision: HomeRevision) {
    if (localId != revision.localId || videoId.isBlank() || role != "video") fail(Problem.SIGNATURE)
    try {
        Member(1, role, path, size, sha256).check()
    } catch (_: IllegalArgumentException) {
        fail(Problem.SIGNATURE)
    }
}

internal fun Cover.validate() {
    if (size !in 1..4L * 1024 * 1024) fail(Problem.DAMAGED)
    try {
        Member(1, "cover", path, size, sha256).check()
    } catch (_: IllegalArgumentException) {
        fail(Problem.SIGNATURE)
    }
}

internal fun Cover.matches(bytes: ByteArray) =
    bytes.size.toLong() == size && bytes.toByteString().sha256().hex() == sha256

internal fun JsonObject.string(key: String): String =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.asString ?: fail(Problem.RESPONSE)

internal fun JsonObject.integer(key: String) =
    (get(key) as? JsonPrimitive)?.takeIf { it.isNumber }?.asString?.toLongOrNull()

internal fun JsonObject.boolean(key: String) =
    (get(key) as? JsonPrimitive)?.takeIf { it.isBoolean }?.asBoolean

internal fun parseResponse(bytes: ByteArray, integersOnly: Boolean = false): JsonObject =
    parseDocument(bytes, integersOnly) as? JsonObject ?: fail(Problem.RESPONSE)

internal fun parseDocument(bytes: ByteArray, integersOnly: Boolean = false): JsonElement = try {
    JsonReader(InputStreamReader(bytes.inputStream(), Charsets.UTF_8.newDecoder())).use {
        it.strictness = Strictness.STRICT
        val root = it.element(0, integersOnly)
        require(it.peek() == JsonToken.END_DOCUMENT)
        root
    }
} catch (_: Exception) {
    fail(Problem.RESPONSE)
}

// 拒绝重复字段、类型强转及过深嵌套，尤其避免权限位被覆盖或舍入。
private fun JsonReader.element(depth: Int, integersOnly: Boolean): JsonElement {
    require(depth < 32)
    return when (peek()) {
        JsonToken.BEGIN_OBJECT -> JsonObject().also {
            beginObject()
            while (hasNext()) {
                val key = nextName()
                require(!it.has(key))
                it.add(key, element(depth + 1, integersOnly))
            }
            endObject()
        }
        JsonToken.BEGIN_ARRAY -> JsonArray().also {
            beginArray()
            while (hasNext()) it.add(element(depth + 1, integersOnly))
            endArray()
        }
        JsonToken.STRING -> JsonPrimitive(nextString())
        JsonToken.NUMBER -> nextString().toLongOrNull()?.let(::JsonPrimitive) ?: if (integersOnly) fail(Problem.RESPONSE) else JsonNull.INSTANCE
        JsonToken.BOOLEAN -> JsonPrimitive(nextBoolean())
        JsonToken.NULL -> JsonNull.INSTANCE.also { nextNull() }
        else -> fail(Problem.RESPONSE)
    }
}
