package com.blitz.core.cloud

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    private val JsonObject.album get() = getAsJsonArray("items")[0].asJsonObject
    private val JsonObject.video get() = getAsJsonArray("items")[1].asJsonObject
    private val JsonObject.members get() = getAsJsonArray("members")
    private val JsonObject.firstMember get() = members[0].asJsonObject

    private fun read(data: JsonObject): Catalog {
        val bytes = data.bytes()
        return CloudV1.readCatalog(marker(markerFor(bytes)), bytes)
    }

    private fun reject(change: JsonObject.() -> Unit) {
        val data = json().apply(change)
        val error = assertThrows(InvalidPublication::class.java) { read(data) }
        assertEquals(InvalidPublication.Stage.CATALOG, error.stage)
        assertNull(error.cause)
    }

    @Test fun originalMixedIndexRetainsEveryMemberAndDistinctNamesakes() {
        val catalog = CloudV1.readCatalog(marker(), fixture("catalog"))
        assertEquals("demo", catalog.libraryId)
        assertEquals("v1", catalog.versionId)
        assertEquals(listOf(Label("a1", "小明"), Label("a2", "小明")), catalog.authors)
        assertEquals(listOf("local-1", "10002"), catalog.items.map { it.id })
        assertEquals(listOf("image", "live", "image"), catalog.items.first().members.map { it.role })
        assertEquals(listOf(1, 1, 2), catalog.items.first().members.map { it.ordinal })
        val video = catalog.items.last()
        assertTrue(video.cloudOnly && video.collected && !video.liked)
        assertEquals(listOf("legacyA"), video.tagKeys)
        assertNull(video.downloadedAtMs)
        assertNull(video.publishedAtSec)
        assertNull(video.diggCount)
        assertNull(video.cover)
    }

    @Test fun optionalSummaryAndExplicitUnits() {
        val modified = json().apply {
            album.remove("summary")
            video.addProperty("summary", "摘要")
            video.addProperty("id", "00000000000000000001")
            video.addProperty("downloadedAtMs", 1_700_000_000_123L)
            video.addProperty("publishedAtSec", 1_700_000_000L)
            video.addProperty("diggCount", 0)
            video.add("cover", album.firstMember.deepCopy().apply { addProperty("role", "cover") })
            video.add("extra", JsonArray())
        }
        val catalog = read(modified)
        assertNull(catalog.items.first().summary)
        val video = catalog.items.last()
        assertEquals("摘要", video.summary)
        assertEquals("00000000000000000001", video.id)
        assertEquals(1_700_000_000_123L, video.downloadedAtMs)
        assertEquals(1_700_000_000L, video.publishedAtSec)
        assertEquals(0L, video.diggCount)
        assertEquals("cover", video.cover?.role)
    }

    @Test fun wrongIdentityDuplicateKeysAndDanglingRelationships() {
        reject { addProperty("schemaVersion", 2) }
        reject { addProperty("libraryId", "other") }
        reject { addProperty("versionId", "other") }
        for (field in listOf("authors", "tags", "items")) {
            reject { getAsJsonArray(field).apply { add(get(0).deepCopy()) } }
        }
        reject { video.addProperty("authorKey", "missing") }
        reject { video.getAsJsonArray("tagKeys").add("missing") }
        reject { album.addProperty("id", " ") }
        reject { getAsJsonArray("authors")[0].asJsonObject.addProperty("key", "") }
        reject { video.addProperty("type", "other") }
    }

    @Test fun missingAndWrongTypesAcrossEveryLevel() {
        fun checkFields(target: JsonObject.() -> JsonObject) {
            for (field in json().target().keySet()) {
                if (field != "summary") reject { target().remove(field) }
                reject { target().add(field, JsonObject()) }
            }
        }
        checkFields { this }
        checkFields { getAsJsonArray("authors")[0].asJsonObject }
        checkFields { getAsJsonArray("tags")[0].asJsonObject }
        checkFields { video }
        checkFields { album.firstMember }
        for (field in listOf("liked", "collected", "cloudOnly")) {
            reject { video.addProperty(field, "false") }
            reject { video.add(field, JsonNull.INSTANCE) }
            reject { video.addProperty(field, 0) }
        }
        for (field in listOf("publishedAtSec", "downloadedAtMs", "diggCount")) {
            reject { video.addProperty(field, "1") }
            reject { video.addProperty(field, -1) }
        }
        reject { video.addProperty("id", 10002) }
        reject { video.addProperty("title", true) }
        reject { video.addProperty("summary", 0) }
        reject { video.getAsJsonArray("tagKeys").add(1) }
        reject { video.firstMember.addProperty("size", "6") }
        reject { video.firstMember.addProperty("ordinal", 1.1) }
        reject { getAsJsonArray("tags")[0].asJsonObject.addProperty("name", false) }
        reject { getAsJsonArray("items").add(JsonNull.INSTANCE) }
    }

    @Test fun coversAndVideoMembers() {
        reject { video.add("cover", album.firstMember) }
        reject { video.add("cover", video.firstMember.deepCopy().apply { addProperty("role", "cover") }) }
        reject {
            video.add("cover", album.firstMember.deepCopy().apply {
                addProperty("role", "cover")
                addProperty("ordinal", 0)
            })
        }
        reject { video.members.remove(0) }
        reject { video.members.add(video.firstMember.deepCopy()) }
        reject { video.firstMember.addProperty("ordinal", 2) }
        reject { video.firstMember.addProperty("role", "live") }
        reject { video.firstMember.addProperty("size", MAX_FILE_BYTES + 1) }
        reject { video.firstMember.addProperty("sha256", "c".repeat(64)) }
        reject { video.firstMember.addProperty("path", "../video.mp4") }
    }

    @Test fun damagedAlbumInvalidatesEntirePublication() {
        reject { album.members.remove(0) }
        reject { album.members[1].asJsonObject.addProperty("ordinal", 2) }
        reject { album.members[2].asJsonObject.addProperty("ordinal", 3) }
        reject { album.members.set(2, album.members[1].deepCopy()) }
        reject { album.members[1].asJsonObject.addProperty("role", "video") }
        reject { album.firstMember.addProperty("role", "cover") }
        reject { album.firstMember.addProperty("size", 0) }
        reject { album.firstMember.addProperty("path", album.firstMember["path"].asString.replace(".jpg", ".mp4")) }
    }
}
