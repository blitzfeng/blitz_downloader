package com.blitzfeng.core.pairing

import com.blitz.core.cloud.safeId
import com.google.gson.Gson
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.URI

enum class Outcome(val hint: String) {
    SAVED("配置已保存，建库与列表同步进度请在东看看查看"),
    REJECTED("配对已取消"), EXPIRED("二维码已过期，请刷新"),
    INVALID("配对信息无效，请更新应用或重新扫码"),
    UNREACHABLE("设备无法访问网盘，请检查设备网络和站点"),
    IDENTITY("请核对独立只读账号和密码"), LIBRARY("请检查目标库和完整发布"),
    STORAGE("设备无法保存配置"),
}

fun siteRoot(raw: String): String? = try {
    val uri = URI(raw)
    require(uri.scheme.equals("https", true) && !uri.rawAuthority.isNullOrEmpty())
    require(uri.rawAuthority.none { it in "@%" } && !uri.rawAuthority.endsWith(':'))
    require(uri.rawQuery == null && uri.rawFragment == null && !uri.rawPath.contains("//"))
    require(!uri.rawPath.contains("%2f", true))
    raw.toHttpUrl().newBuilder().encodedPath("/").apply {
        for (part in uri.path.split('/').filter { it.isNotEmpty() }) {
            require(part != "." && part != ".." && part.none { it.isISOControl() || it in "\\%?#;\uFFFD" })
            addPathSegment(part)
        }
        addPathSegment("")
    }.build().toString()
} catch (_: Exception) { null }

class Candidate(site: String, val libraryId: String, val username: String, val password: String) {
    val site = requireNotNull(siteRoot(site))
    init {
        require(safeId.matches(libraryId) && username.isNotBlank() && username == username.trim())
        require(username.none(Char::isISOControl) && password.isNotEmpty())
    }
}

internal fun ByteArray.token() = toByteString().base64Url().trimEnd('=')
private fun token(raw: String): String {
    val bytes = requireNotNull(raw.decodeBase64())
    require(bytes.size == 32 && bytes.toByteArray().token() == raw)
    return raw
}

class Invitation internal constructor(
    val ip: String, val port: Int, internal val ticket: String, internal val pin: String,
) {
    internal fun encode() = json.toJson(mapOf("v" to 1, "ip" to ip, "port" to port,
        "ticket" to ticket, "pin" to pin, "ttl" to 180))

    companion object {
        fun parse(raw: String): Invitation? = try {
            require(raw.length <= 1024)
            val fields = decode(raw.encodeToByteArray(throwOnInvalidSequence = true), 1024)
            fields.only("ip", "port", "ticket", "pin", "ttl")
            require(fields["ttl"] == "180" && privateIp(fields.getValue("ip")))
            val port = fields.getValue("port").toInt()
            require(port in 1024..65535)
            Invitation(fields.getValue("ip"), port, token(fields.getValue("ticket")), token(fields.getValue("pin")))
        } catch (_: Exception) { null }
    }
}

private val json = Gson()
private const val LIMIT = 16384
private fun decode(bytes: ByteArray, limit: Int): Map<String, String> {
    require(bytes.size in 1..limit)
    val text = bytes.decodeToString(throwOnInvalidSequence = true)
    require(!text.startsWith('\uFEFF'))
    val fields = mutableMapOf<String, String>()
    JsonReader(text.reader()).use { reader ->
        reader.strictness = Strictness.STRICT
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            require(key !in fields && fields.size < 6)
            val number = key in setOf("v", "port", "ttl")
            require(reader.peek() == if (number) JsonToken.NUMBER else JsonToken.STRING)
            val value = reader.nextString()
            if (number) require(value.matches(Regex("[0-9]+")))
            value.encodeToByteArray(throwOnInvalidSequence = true)
            fields[key] = value
        }
        reader.endObject()
        require(reader.peek() == JsonToken.END_DOCUMENT && fields.remove("v") == "1")
    }
    return fields
}

private fun Map<String, String>.only(vararg keys: String) = require(this.keys == keys.toSet())

class InvalidConfigFrame internal constructor() : IllegalArgumentException()

internal class EncodedFrame(private val bytes: ByteArray) {
    init { require(bytes.size in 1..LIMIT) }

    fun write(out: DataOutputStream) {
        out.writeInt(bytes.size)
        out.write(bytes)
        out.flush()
    }
}

internal sealed class Frame(val type: String) {
    class Hello(val ticket: String) : Frame("hello")
    class Peer(val device: String, val code: String) : Frame("peer") {
        init {
            require(device.length in 1..64 && device.isNotBlank() && device.none {
                it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()
            })
            require(code.matches(Regex("[0-9]{6}")))
        }
    }
    object Ready : Frame("ready")
    class Config(val input: Candidate) : Frame("config")
    class Result(val status: Outcome) : Frame("result")

    fun write(out: DataOutputStream) = encode().write(out)

    fun encode(): EncodedFrame {
        val values = mutableMapOf<String, Any>("v" to 1, "type" to type)
        when (this) {
            is Hello -> values["ticket"] = token(ticket)
            is Peer -> { values["device"] = device; values["code"] = code }
            Ready -> Unit
            is Config -> with(input) {
                values["site"] = site
                values["libraryId"] = libraryId
                values["username"] = username
                values["password"] = password
            }
            is Result -> values["status"] = status.name.lowercase()
        }
        return EncodedFrame(json.toJson(values).encodeToByteArray(throwOnInvalidSequence = true))
    }

    companion object {
        fun read(stream: DataInputStream, started: () -> Unit = {}): Frame {
            val first = stream.readUnsignedByte()
            started()
            require(first == 0)
            val length = (stream.readUnsignedByte() shl 16) or stream.readUnsignedShort()
            require(length in 1..LIMIT)
            val fields = decode(ByteArray(length).also(stream::readFully), LIMIT)
            fun value(name: String) = fields.getValue(name)
            return when (value("type")) {
                "hello" -> { fields.only("type", "ticket"); Hello(token(value("ticket"))) }
                "peer" -> { fields.only("type", "device", "code"); Peer(value("device"), value("code")) }
                "ready" -> { fields.only("type"); Ready }
                "config" -> {
                    fields.only("type", "site", "libraryId", "username", "password")
                    Config(Candidate(value("site"), value("libraryId"), value("username"), value("password")))
                }
                "result" -> {
                    fields.only("type", "status")
                    Result(Outcome.entries.single { it.name.lowercase() == value("status") })
                }
                else -> error("invalid")
            }
        }
    }
}
