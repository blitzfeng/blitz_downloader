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

internal class LibraryFixture : AutoCloseable {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "p12-${UUID.randomUUID()}.db"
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
        context.deleteDatabase(name)
    }
}

internal class Sample(
    count: Int,
    val sequence: Int = 1,
    val library: String = "demo",
    tagName: String = "同名",
    swap: Boolean = false,
    title: String = "合成短片",
    cover: Boolean = true,
) {
    private val version = "v$sequence"
    private val parent = if (sequence == 1) "null" else "\"v${sequence - 1}\""
    val bytes = buildString {
        val labels = """[{"key":"0","name":"同名"},{"key":"1","name":"同名"}]"""
        append("""{"schemaVersion":1,"libraryId":"$library","versionId":"$version","authors":$labels,"tags":${labels.replaceFirst("同名", tagName)},"items":[""")
        for (i in 0 until count) {
            if (i > 0) append(',')
            val key = i % 2
            val tag = if (swap && i == 0) 1 else key
            val hash = i.toString(16).padStart(64, 'a')
            fun member(role: String, ext: String) =
                """{"ordinal":1,"role":"$role","path":"media/aa/$hash.$ext","size":1024,"sha256":"$hash"}"""
            val image = if (cover) member("cover", "jpg") else "null"
            val published = if (i % 3 == 0) null else i % 17
            val downloaded = if (i == 0) null else i % 7
            append("""{"id":"0$i","authorKey":"$key","tagKeys":["$tag"],"type":"video","title":"$title$i","downloadedAtMs":$downloaded,"publishedAtSec":$published,"diggCount":${i % 5},"liked":false,"collected":true,"cloudOnly":true,"cover":$image,"members":[${member("video", "mp4")}]}""")
        }
        append("]}")
    }.toByteArray()
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    val marker = """{"schemaVersion":1,"libraryId":"$library","versionId":"$version","sequence":$sequence,"parentVersionId":$parent,"completedAt":1,"catalog":{"path":"versions/$version/catalog.json","size":${bytes.size},"sha256":"$digest"}}""".toByteArray()

    fun decode() = readVideoCatalog(library, "$sequence-$version.json", marker, bytes)
}
