package com.blitzfeng.blitzwatch.data.connection

import com.blitzfeng.blitzwatch.data.library.EditArgument
import com.blitzfeng.blitzwatch.data.library.PendingEdit
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

internal data class PlaylistAccess(val space: String, val generation: String, val head: Long, val writable: Boolean,
    val backup: String)
internal data class RemoteMember(val video: String, val relation: String)
internal data class RemoteList(val id: String, val version: Long, val name: String, val manual: Long,
    val epoch: Long, val deleted: Long?, val source: String?, val members: List<RemoteMember>)
internal data class Event(val id: String, val version: Long, val row: RemoteList?)
internal data class Page(val cursor: Long, val more: Boolean, val events: List<Event>)
internal data class Receipt(val version: Long, val conflict: String?, val applied: Boolean)

internal enum class SyncIssue(val hint: String, val permanent: Boolean = false) {
    LOGIN("请重新登录"), DENIED("请检查列表授权"), MISSING("未部署列表服务"),
    TIMEOUT("列表服务超时"), NETWORK("列表服务暂不可用"), REDIRECT("已拒绝重定向"),
    RESPONSE("列表响应异常"), IDENTITY("身份服务暂不可用"), SPACE("授权空间已更改，请核对原绑定"),
    RESYNC("服务基础已变化，请核对"), REVIEW("无法确认编辑依据，请核对后另存", true),
    NAME("名称已占用，请改名另存", true), EXISTS("列表身份重复，请核对", true),
    MISMATCH("操作身份不符，请核对", true), INVALID("编辑参数无效，请核对", true),
    LARGE("编辑超过 4 MiB，请减少成员后另存", true), EXPIRED("恢复已过期", true),
    STORAGE("同步保存失败，请检查本机存储")
}
internal class SyncFailure(val issue: SyncIssue) : Exception(issue.name)

private val keyPattern = Regex("[A-Za-z0-9_-]{1,80}")
private val uuidPattern = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private fun JsonObject.uuid(k: String) = string(k).also { require(uuidPattern.matches(it)) }
private fun JsonObject.key(k: String) = string(k).also { require(keyPattern.matches(it)) }
private fun JsonObject.number(k: String, min: Long = 0) = requireNotNull(integer(k)).also { require(it >= min) }
private fun JsonObject.optional(k: String) = if (get(k).isJsonNull) null else number(k)
private fun JsonObject.flag(k: String) = requireNotNull(boolean(k))
private fun JsonObject.fields(vararg keys: String) = require(keySet() == keys.toSet())
internal fun validLabel(s: String) = s.isNotBlank() && "://" !in s && s.none { it.isISOControl() } &&
    s.toByteArray().decodeToString() == s

// 每次删除与恢复各占一个版本。用除法比较，避免对不可信的 Long 乘二溢出。
internal fun validDeletionCycle(version: Long, epoch: Long, deleted: Long?): Boolean =
    version >= 1 && if (deleted == null) epoch in 0..(version - 1) / 2
    else epoch in 1..version / 2 && deleted in 0..Long.MAX_VALUE - 2592000000L

private fun JsonObject.listEvent(): Event {
    val id = uuid("playlistId")
    val source = if (has("conflictOf")) uuid("conflictOf") else null
    require(source != id && size() == if (source == null) 7 else 8)
    val name = string("name")
    require(validLabel(name) && name.trim() == name)
    val seen = hashSetOf<String>()
    val members = getAsJsonArray("members").mapIndexed { index, element ->
        with(element.asJsonObject) {
            fields("videoId", "ordinal", "relation")
            val video = string("videoId")
            require(number("ordinal") == index.toLong() && validLabel(video) && seen.add(video))
            RemoteMember(video, uuid("relation"))
        }
    }
    val deleted = optional("deletedAt")
    val epoch = number("deletionEpoch")
    val version = number("version", 1)
    require(validDeletionCycle(version, epoch, deleted))
    return Event(id, version, RemoteList(id, version, name, number("manual"), epoch, deleted, source, members))
}

private fun error(status: Int, code: String) = when (status to code) {
    400 to "invalid_request" -> SyncIssue.INVALID
    401 to "login_required" -> SyncIssue.LOGIN
    403 to "forbidden" -> SyncIssue.DENIED
    409 to "resync_required" -> SyncIssue.RESYNC
    409 to "name_taken" -> SyncIssue.NAME
    409 to "playlist_exists" -> SyncIssue.EXISTS
    409 to "operation_mismatch" -> SyncIssue.MISMATCH
    410 to "expired" -> SyncIssue.EXPIRED
    413 to "too_large" -> SyncIssue.LARGE
    503 to "identity_unavailable" -> SyncIssue.IDENTITY
    503 to "unavailable" -> SyncIssue.NETWORK
    else -> SyncIssue.RESPONSE
}

internal class PlaylistApi(
    client: OkHttpClient, private val session: Session, private val library: String,
    private val requiredSpace: String? = null,
) {
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()
    private val root = session.site.newBuilder().addPathSegments("watch-api/v1/libraries")
        .addPathSegment(library).addPathSegment("").build()

    private suspend fun <T> request(path: String, payload: JsonObject? = null, parse: JsonObject.() -> T): T {
        require(root.isHttps && keyPattern.matches(library))
        val builder = Request.Builder().url(requireNotNull(root.resolve(path))).header("Authorization", session.token)
        if (payload != null) {
            val bytes = payload.toString().toByteArray()
            if (bytes.size > 4194304) throw SyncFailure(SyncIssue.LARGE)
            builder.post(bytes.toRequestBody("application/json".toMediaType()))
        }
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(builder.build())
            if (path == "access") call.timeout().timeout(8, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    val issue = if (e is InterruptedIOException) SyncIssue.TIMEOUT else SyncIssue.NETWORK
                    continuation.resumeWith(Result.failure(SyncFailure(issue)))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use {
                            if (it.code in 300..399) throw SyncFailure(SyncIssue.REDIRECT)
                            if (it.code == 404) throw SyncFailure(SyncIssue.MISSING)
                            val body = requireNotNull(it.body)
                            val limit = if (it.code == 200 && payload == null && path != "access") 16L shl 20 else 65536L
                            require(body.contentType()?.let { type -> type.type == "application" && type.subtype == "json" } == true)
                            val input = body.source()
                            require(body.contentLength() <= limit && !input.request(limit + 1))
                            val obj = parseResponse(input.readByteArray(), integersOnly = true)
                            if (it.code != 200) {
                                obj.fields("code")
                                throw SyncFailure(error(it.code, obj.string("code")))
                            }
                            Result.success(obj.parse())
                        }
                    } catch (e: Exception) {
                        Result.failure(e as? SyncFailure ?: SyncFailure(when (e) {
                            is InterruptedIOException -> SyncIssue.TIMEOUT
                            is IOException -> SyncIssue.NETWORK
                            else -> SyncIssue.RESPONSE
                        }))
                    }
                    continuation.resumeWith(result)
                }
            })
        }
    }

    suspend fun probe() = try {
        if (access().writable) "列表可读写" else "列表只读，本机编辑待同步"
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        (e as? SyncFailure)?.issue?.hint ?: "列表权限未检测"
    }

    suspend fun access() = request("access") {
        fields("libraryId", "spaceId", "generation", "head", "canEdit", "backup")
        require(string("libraryId") == library)
        val status = with(getAsJsonObject("backup")) {
            fields("pending", "failed", "savedAt")
            val pending = flag("pending")
            val saved = optional("savedAt")
            when {
                flag("failed") -> "服务备份失败"
                pending || saved == null -> "等待备份"
                else -> "已备份"
            }
        }
        val space = key("spaceId")
        if (requiredSpace != null && space != requiredSpace) throw SyncFailure(SyncIssue.SPACE)
        PlaylistAccess(space, key("generation"), number("head"), flag("canEdit"), status)
    }

    suspend fun snapshot(a: PlaylistAccess) = request("snapshot") {
        fields("libraryId", "spaceId", "generation", "cursor", "playlists")
        if (string("libraryId") != library || key("spaceId") != a.space) throw SyncFailure(SyncIssue.SPACE)
        if (key("generation") != a.generation) throw SyncFailure(SyncIssue.RESYNC)
        val ids = hashSetOf<String>()
        val names = hashSetOf<String>()
        val events = getAsJsonArray("playlists").map {
            val event = it.asJsonObject.listEvent()
            val row = requireNotNull(event.row)
            require(ids.add(row.id) && (row.deleted != null || names.add(row.name)))
            event
        }
        Page(number("cursor", a.head), false, events)
    }

    suspend fun changes(a: PlaylistAccess, after: Long, limit: Int = 4) =
        request("changes?generation=${a.generation}&after=$after&limit=$limit") {
            fields("generation", "changes", "next", "hasMore")
            if (key("generation") != a.generation) throw SyncFailure(SyncIssue.RESYNC)
            var next = after
            val events = getAsJsonArray("changes").map {
                with(it.asJsonObject) {
                    require(next < Long.MAX_VALUE && number("sequence") == ++next)
                    if (has("purged")) {
                        fields("sequence", "purged", "version")
                        Event(uuid("purged"), number("version", 1), null)
                    } else {
                        fields("sequence", "playlist")
                        getAsJsonObject("playlist").listEvent()
                    }
                }
            }
            val more = flag("hasMore")
            require(events.size <= limit && number("next") == next && if (more) events.size == limit else next >= a.head)
            Page(next, more, events)
        }

    suspend fun post(a: PlaylistAccess, op: PendingEdit, args: List<EditArgument>): Receipt {
        if (op.name?.let { !validLabel(it) } == true || args.any { !validLabel(it.videoId) })
            throw SyncFailure(SyncIssue.INVALID)
        val body = JsonObject().apply {
            addProperty("generation", a.generation)
            addProperty("format", op.format)
            addProperty("operationId", op.operationId)
            addProperty("playlistId", op.playlistId)
            addProperty("baseVersion", op.baseVersion)
            addProperty("kind", op.kind)
            op.name?.let { addProperty("name", it) }
            op.manual?.let { addProperty("manual", it) }
            add("arguments", com.google.gson.JsonArray().apply {
                args.forEach {
                    add(JsonObject().apply {
                        addProperty("videoId", it.videoId)
                        addProperty("relation", it.relation)
                        addProperty("ordinal", it.ordinal)
                    })
                }
            })
        }
        return request("operations", body) {
            require(uuid("operationId") == op.operationId && uuid("playlistId") == op.playlistId)
            val conflict = when (string("outcome")) {
                "applied", "unchanged" -> null
                "conflict" -> uuid("conflictId").also { require(it != op.playlistId) }
                else -> error("回执异常")
            }
            require(size() == if (conflict == null) 4 else 5)
            val version = number("version", op.baseVersion ?: 1)
            val applied = string("outcome") == "applied"
            if (op.kind == "create") require(version == 1L && applied)
            if (applied) require(version > (op.baseVersion ?: 0))
            Receipt(version, conflict, applied)
        }
    }
}
