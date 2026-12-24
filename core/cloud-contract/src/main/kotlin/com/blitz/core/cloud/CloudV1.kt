package com.blitz.core.cloud

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.InputStreamReader
import java.security.MessageDigest

/** 错误只标明校验阶段，不能附带 Gson 的原始异常、字段路径或私有数据。 */
class InvalidPublication internal constructor(val stage: Stage) : IllegalArgumentException(stage.name) {
    enum class Stage { COMMIT, CONTENT, CATALOG }
}

object CloudV1 {
    fun readCommit(expectedLibraryId: String, fileName: String, bytes: ByteArray): PublicCommit =
        validate(InvalidPublication.Stage.COMMIT) {
            val commit = bytes.decode { readCommitFields() }
            commit.check()
            require(commit.libraryId == expectedLibraryId && commit.name == fileName)
            commit
        }

    fun readCatalog(commit: PublicCommit, bytes: ByteArray): Catalog {
        validate(InvalidPublication.Stage.COMMIT) { commit.check() }
        validate(InvalidPublication.Stage.CONTENT) {
            require(bytes.size.toLong() == commit.catalog.size)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            require(digest.joinToString("") { "%02x".format(it) } == commit.catalog.sha256)
        }
        return validate(InvalidPublication.Stage.CATALOG) {
            val catalog = bytes.decode { readCatalogFields() }
            require(catalog.libraryId == commit.libraryId && catalog.versionId == commit.versionId)
            catalog.check()
            catalog
        }
    }
}

private inline fun <T> validate(stage: InvalidPublication.Stage, read: () -> T): T = try {
    read()
} catch (_: IOException) {
    throw InvalidPublication(stage)
} catch (_: IllegalArgumentException) {
    throw InvalidPublication(stage)
} catch (_: IllegalStateException) {
    throw InvalidPublication(stage)
}

private inline fun <T> ByteArray.decode(read: JsonReader.() -> T): T {
    // 解码器遇到非法 UTF-8 直接失败。按流读取，不另建整份字符串或 JSON 树。
    val input = InputStreamReader(inputStream(), Charsets.UTF_8.newDecoder())
    return JsonReader(input).use { reader ->
        reader.strictness = Strictness.STRICT
        val result = reader.read()
        require(reader.peek() == JsonToken.END_DOCUMENT)
        result
    }
}

private inline fun JsonReader.fields(read: (String) -> Unit): Set<String> {
    beginObject()
    val names = HashSet<String>()
    while (hasNext()) {
        val name = nextName()
        require(names.add(name))
        read(name)
    }
    endObject()
    return names
}

private fun JsonReader.string(): String {
    require(peek() == JsonToken.STRING)
    return nextString()
}

private fun JsonReader.integer(): Long {
    require(peek() == JsonToken.NUMBER)
    // 避免 nextLong 经 Double 回退时将小数、溢出值舍入为合法整数。
    return nextString().toLong()
}

private inline fun <T> JsonReader.nullable(read: () -> T): T? {
    if (peek() != JsonToken.NULL) return read()
    nextNull()
    return null
}

private fun JsonReader.readCommitFields(): PublicCommit {
    var schemaVersion: Int? = null
    var libraryId: String? = null
    var versionId: String? = null
    var sequence: Long? = null
    var parentVersionId: String? = null
    var completedAt: Long? = null
    var catalog: Ref? = null
    val names = fields { name ->
        when (name) {
            "schemaVersion" -> schemaVersion = intValue()
            "libraryId" -> libraryId = string()
            "versionId" -> versionId = string()
            "sequence" -> sequence = integer()
            "parentVersionId" -> parentVersionId = nullable { string() }
            "completedAt" -> completedAt = integer()
            "catalog" -> catalog = readRef()
            else -> skipValue()
        }
    }
    require("parentVersionId" in names)
    return PublicCommit(
        requireNotNull(schemaVersion), requireNotNull(libraryId), requireNotNull(versionId),
        requireNotNull(sequence), parentVersionId, requireNotNull(completedAt), requireNotNull(catalog)
    )
}

private fun JsonReader.intValue(): Int = integer().also {
    require(it in Int.MIN_VALUE..Int.MAX_VALUE)
}.toInt()

private fun JsonReader.readRef(): Ref {
    var path: String? = null
    var size: Long? = null
    var sha256: String? = null
    fields { name ->
        when (name) {
            "path" -> path = string()
            "size" -> size = integer()
            "sha256" -> sha256 = string()
            else -> skipValue()
        }
    }
    return Ref(requireNotNull(path), requireNotNull(size), requireNotNull(sha256))
}

private inline fun <T> JsonReader.array(read: () -> T): List<T> {
    beginArray()
    val values = ArrayList<T>()
    while (hasNext()) values.add(read())
    endArray()
    return values
}

private fun JsonReader.readCatalogFields(): Catalog {
    var schemaVersion: Int? = null
    var libraryId: String? = null
    var versionId: String? = null
    var authors: List<Label>? = null
    var tags: List<Label>? = null
    var items: List<Item>? = null
    fields { name ->
        when (name) {
            "schemaVersion" -> schemaVersion = intValue()
            "libraryId" -> libraryId = string()
            "versionId" -> versionId = string()
            "authors" -> authors = array { readLabel() }
            "tags" -> tags = array { readLabel() }
            "items" -> items = array { readItem() }
            else -> skipValue()
        }
    }
    return Catalog(
        requireNotNull(schemaVersion), requireNotNull(libraryId), requireNotNull(versionId),
        requireNotNull(authors), requireNotNull(tags), requireNotNull(items)
    )
}

private fun JsonReader.readLabel(): Label {
    var key: String? = null
    var name: String? = null
    fields { field ->
        when (field) {
            "key" -> key = string()
            "name" -> name = string()
            else -> skipValue()
        }
    }
    return Label(requireNotNull(key), requireNotNull(name))
}

private fun JsonReader.readItem(): Item {
    var id: String? = null
    var authorKey: String? = null
    var tagKeys: List<String>? = null
    var type: String? = null
    var title: String? = null
    var downloadedAtMs: Long? = null
    var publishedAtSec: Long? = null
    var diggCount: Long? = null
    var liked: Boolean? = null
    var collected: Boolean? = null
    var cloudOnly: Boolean? = null
    var cover: Member? = null
    var members: List<Member>? = null
    var summary: String? = null
    val names = fields { name ->
        when (name) {
            "id" -> id = string()
            "authorKey" -> authorKey = string()
            "tagKeys" -> tagKeys = array { string() }
            "type" -> type = string()
            "title" -> title = string()
            "downloadedAtMs" -> downloadedAtMs = nullable { integer() }
            "publishedAtSec" -> publishedAtSec = nullable { integer() }
            "diggCount" -> diggCount = nullable { integer() }
            "liked" -> liked = nextBoolean()
            "collected" -> collected = nextBoolean()
            "cloudOnly" -> cloudOnly = nextBoolean()
            "cover" -> cover = nullable { readMember() }
            "members" -> members = array { readMember() }
            "summary" -> summary = nullable { string() }
            else -> skipValue()
        }
    }
    // 可空字段仍须显式出现，只有旧版可省略的 summary 例外。
    require("downloadedAtMs" in names && "publishedAtSec" in names && "diggCount" in names && "cover" in names)
    return Item(
        requireNotNull(id), requireNotNull(authorKey), requireNotNull(tagKeys), requireNotNull(type),
        requireNotNull(title), downloadedAtMs, publishedAtSec, diggCount,
        requireNotNull(liked), requireNotNull(collected), requireNotNull(cloudOnly), cover,
        requireNotNull(members), summary
    )
}

private fun JsonReader.readMember(): Member {
    var ordinal: Int? = null
    var role: String? = null
    var path: String? = null
    var size: Long? = null
    var sha256: String? = null
    fields { name ->
        when (name) {
            "ordinal" -> ordinal = intValue()
            "role" -> role = string()
            "path" -> path = string()
            "size" -> size = integer()
            "sha256" -> sha256 = string()
            else -> skipValue()
        }
    }
    return Member(
        requireNotNull(ordinal), requireNotNull(role), requireNotNull(path), requireNotNull(size), requireNotNull(sha256)
    )
}
