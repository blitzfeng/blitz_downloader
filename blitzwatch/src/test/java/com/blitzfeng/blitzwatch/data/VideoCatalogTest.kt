package com.blitzfeng.blitzwatch.data

import com.blitz.core.cloud.InvalidPublication
import com.blitz.core.cloud.Label
import com.blitz.core.cloud.Ref
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class VideoCatalogTest {
    private val commit = File("../docs/cloud-v1/commit.json").readBytes()
    private val catalog = File("../docs/cloud-v1/catalog.json").readBytes()

    private fun read(marker: ByteArray = commit, bytes: ByteArray = catalog) =
        readVideoCatalog("demo", "1-v1.json", marker, bytes)

    private fun modified(change: JsonArray.() -> Unit): VideoCatalog {
        val data = JsonParser.parseString(catalog.decodeToString()).asJsonObject
        data.getAsJsonArray("items").change()
        val bytes = data.toString().toByteArray()
        val marker = JsonParser.parseString(commit.decodeToString()).asJsonObject
        marker.getAsJsonObject("catalog").apply {
            addProperty("size", bytes.size)
            addProperty("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        }
        return read(marker.toString().toByteArray(), bytes)
    }

    @Test fun readsOriginalPublishedVideoByStableKeys() {
        val result = read()
        assertEquals("demo", result.commit.libraryId)
        assertEquals(1L, result.commit.sequence)
        assertEquals("v1", result.commit.versionId)
        assertEquals(Ref("versions/v1/catalog.json", 2172,
            "c13b0caf800a30833c5574a95c21584b059e356901ac9bc58e72ac6744ba7cec"), result.commit.catalog)
        val video = result.videos.single()
        assertEquals("10002", video.item.id)
        assertTrue(video.item.cloudOnly)
        assertEquals(Label("a2", "小明"), video.author)
        assertEquals(listOf(Label("legacyA", "旧标签")), video.tags)
        val file = video.item.members.single()
        val digest = "817671e191f0b3998517e8c9bca087765df019d30ddd5949f7230c39978e1ff4"
        assertEquals("video", file.role)
        assertEquals(Ref("media/81/$digest.mp4", 6, digest), file.ref)
    }

    @Test fun albumsAloneYieldAnEmptyList() {
        assertTrue(modified { remove(1) }.videos.isEmpty())
    }

    @Test fun originalOrderAndMediaAreRetainedAcrossAlbums() {
        val result = modified {
            val album = remove(0)
            val other = get(0).asJsonObject.deepCopy()
            other.addProperty("id", "0001")
            other.addProperty("cloudOnly", false)
            val digest = "a".repeat(64)
            other.getAsJsonArray("members")[0].asJsonObject.apply {
                addProperty("sha256", digest)
                addProperty("path", "media/aa/$digest.mp4")
            }
            add(album)
            add(other)
        }
        assertEquals(listOf("10002", "0001"), result.videos.map { it.item.id })
        assertEquals(read().videos.single(), result.videos.first())
        assertEquals("a".repeat(64), result.videos.last().item.members.single().sha256)
    }

    @Test fun privateExtensionsDoNotAffectCandidates() {
        val marker = JsonParser.parseString(commit.decodeToString()).asJsonObject.apply {
            addProperty("keyId", "example-private-field")
            for (name in listOf("database", "restore", "attachments", "tagBase", "future")) {
                add(name, JsonObject().apply { addProperty("unused", "example-private-field") })
            }
        }
        val result = read(marker.toString().toByteArray())
        assertEquals(read(), result)
        assertFalse(result.toString().contains("example-private-field"))
    }

    @Test fun brokenAlbumAfterValidVideoRejectsWholeResult() {
        val error = assertThrows(InvalidPublication::class.java) {
            modified {
                val album = remove(0).asJsonObject
                album.getAsJsonArray("members")[1].asJsonObject.addProperty("ordinal", 2)
                add(album)
            }
        }
        assertEquals(InvalidPublication.Stage.CATALOG, error.stage)
    }
}
