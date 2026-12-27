package com.blitzfeng.blitzwatch

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.connection.LibraryScope
import com.blitzfeng.blitzwatch.data.library.Changes
import com.blitzfeng.blitzwatch.data.library.WatchDatabase
import com.blitzfeng.blitzwatch.data.library.baseline
import com.blitzfeng.blitzwatch.data.library.commit
import com.blitzfeng.blitzwatch.data.library.compare
import com.blitzfeng.blitzwatch.data.readVideoCatalog
import java.security.MessageDigest
import java.util.UUID

internal val demo = LibraryScope("https://localhost/proxy/", 7, "demo")

internal class LibraryFixture(
    private val name: String = "p12-${UUID.randomUUID()}.db",
    private val retain: Boolean = false,
) : AutoCloseable {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun open() = Room.databaseBuilder(context, WatchDatabase::class.java, name).build()
    var db = open()
        private set
    val dao get() = db.library()

    fun reopen() {
        db.close()
        db = open()
    }

    suspend fun apply(sample: Sample, scope: LibraryScope = demo): Changes {
        val base = dao.baseline(scope)
        val delta = dao.compare(scope, base, sample.decode())
        db.commit(base, delta)
        return delta
    }

    override fun close() {
        db.close()
        if (!retain) context.deleteDatabase(name)
    }
}

internal class Sample(
    count: Int,
    val sequence: Int = 1,
    val library: String = "demo",
    tagName: String? = null,
    swap: Boolean = false,
    title: String = "合成短片",
    cover: Boolean = true,
    filterDemo: Boolean = false,
    pictures: List<com.blitzfeng.blitzwatch.data.library.Cover> = emptyList(),
    movie: com.blitz.core.cloud.Digest? = null,
    movies: List<com.blitz.core.cloud.Digest> = emptyList(),
    authorsByIndex: Map<Int, Int> = emptyMap(),
) {
    private val version = "v$sequence"
    private val parent = if (sequence == 1) "null" else "\"v${sequence - 1}\""
    val bytes = buildString {
        val labels = if (pictures.isEmpty()) """[{"key":"0","name":"同名"},{"key":"1","name":"同名"}]"""
            else """[{"key":"0","name":"远山"},{"key":"1","name":"夏川"}]"""
        fun named(vararg names: String) = names.mapIndexed { index, name ->
            """{"key":"$index","name":"$name"}"""
        }.joinToString(",", "[", "]")
        val authors = if (filterDemo) named("远山", "夏川", "一颗橙", "岛上日记", "阿树") else labels
        val tags = if (filterDemo) named(tagName ?: "自然", "旅行", "城市", "海边", "日落", "夜景")
            else labels.replaceFirst("同名", tagName ?: "同名")
        append("""{"schemaVersion":1,"libraryId":"$library","versionId":"$version","authors":$authors,"tags":$tags,"items":[""")
        for (i in 0 until count) {
            if (i > 0) append(',')
            val key = authorsByIndex[i] ?: if (!filterDemo) i % 2 else if (i < 2) 4 else 3 - i % 4
            val tag = if (swap && i == 0) 1 else key
            val keys = if (!filterDemo) "\"$tag\"" else buildList {
                if (i % 2 == 1) add(0)
                if (i % 3 == 1) add(1)
                if (i % 2 == 0) add(2 + (i / 2) % 4)
            }.joinToString(",") { "\"$it\"" }
            val hash = i.toString(16).padStart(64, 'a')
            fun member(role: String, ext: String): String {
                val source = (movies.getOrNull(i) ?: movie)?.takeIf { role == "video" }
                val sha = source?.sha256 ?: hash
                val file = if (source == null) sha else "$sha-${i.toString(16)}"
                return """{"ordinal":1,"role":"$role","path":"media/${sha.take(2)}/$file.$ext","size":${source?.size ?: 1024},"sha256":"$sha"}"""
            }
            val image = when {
                pictures.isNotEmpty() -> pictures[i % pictures.size].let {
                    """{"ordinal":1,"role":"cover","path":"${it.path}","size":${it.size},"sha256":"${it.sha256}"}"""
                }
                cover -> member("cover", "jpg")
                else -> "null"
            }
            val published = when {
                pictures.isNotEmpty() && i == 0 -> 0
                pictures.isNotEmpty() && i > 0 -> 1795000000 + i * 86400
                i % 3 == 0 -> null
                else -> i % 17
            }
            val downloaded = if (pictures.isNotEmpty()) i else if (i == 0) null else i % 7
            append("""{"id":"0$i","authorKey":"$key","tagKeys":[$keys],"type":"video","title":"$title$i","downloadedAtMs":$downloaded,"publishedAtSec":$published,"diggCount":${i % 5},"liked":false,"collected":true,"cloudOnly":true,"cover":$image,"members":[${member("video", "mp4")}]}""")
        }
        append("]}")
    }.toByteArray()
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    val marker = """{"schemaVersion":1,"libraryId":"$library","versionId":"$version","sequence":$sequence,"parentVersionId":$parent,"completedAt":1,"catalog":{"path":"versions/$version/catalog.json","size":${bytes.size},"sha256":"$digest"}}""".toByteArray()

    fun decode() = readVideoCatalog(library, "$sequence-$version.json", marker, bytes)
}
