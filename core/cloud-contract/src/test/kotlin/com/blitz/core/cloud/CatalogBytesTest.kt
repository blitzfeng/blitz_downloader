package com.blitz.core.cloud

import com.blitz.core.cloud.InvalidPublication.Stage
import org.junit.Assert.*
import org.junit.Test

class CatalogBytesTest {
    private fun reject(stage: Stage, block: () -> Unit) {
        val error = assertThrows(InvalidPublication::class.java) { block() }
        assertEquals(stage, error.stage)
        assertEquals(stage.name, error.message)
        assertNull(error.cause)
    }

    @Test fun catalogSizeBoundIsInclusiveAndDoesNotLimitMedia() {
        val data = json()
        val member = data.getAsJsonArray("items")[1].asJsonObject.getAsJsonArray("members")[0].asJsonObject
        member.addProperty("size", MAX_FILE_BYTES)
        val padded = ByteArray(16 * 1024 * 1024) { 32 }
        data.bytes().copyInto(padded)
        val catalog = CloudV1.readCatalog(marker(markerFor(padded)), padded)
        assertEquals(2_147_483_648L, catalog.items.last().members.single().size)

        for (invalid in listOf(byteArrayOf(), padded + 32.toByte())) {
            val bytes = markerFor(invalid)
            reject(Stage.COMMIT) { marker(bytes) }
        }
        reject(Stage.CONTENT) { CloudV1.readCatalog(marker(), byteArrayOf()) }
    }

    @Test fun digestIsOverTheUnmodifiedBytes() {
        val original = fixture("catalog")
        val commit = marker()
        CloudV1.readCatalog(commit, original)
        val replaced = original.copyOf().apply { this[lastIndex] = 32 }
        assertFalse(original.contentEquals(replaced))
        for (bytes in listOf(original.copyOf(original.size - 1), original + 32.toByte(), replaced, json().bytes())) {
            reject(Stage.CONTENT) { CloudV1.readCatalog(commit, bytes) }
        }
        // 两份 JSON 的语义相同，摘要仍不同。
        CloudV1.readCatalog(marker(markerFor(replaced)), replaced)
        val ref = commit.catalog
        for (bad in listOf(ref.sha256.uppercase(), ref.sha256.drop(1), "x".repeat(64))) {
            reject(Stage.COMMIT) { CloudV1.readCatalog(commit.copy(catalog = ref.copy(sha256 = bad)), original) }
        }
        reject(Stage.CONTENT) { CloudV1.readCatalog(commit.copy(catalog = ref.copy(sha256 = "0".repeat(64))), original) }
    }

    @Test fun matchingChecksumCannotHideMalformedUtf8OrJson() {
        val raw = fixture("catalog")
        val malformed = raw.copyOf().apply { this[indexOfFirst { it < 0 }] = 0xff.toByte() }
        val text = raw.decodeToString()
        for (bad in listOf(malformed, raw + raw, "null".toByteArray(), "{".toByteArray(),
            text.replace("\"items\"", "/*ignored*/ \"items\"").toByteArray(),
            text.replace("\"liked\": false", "\"liked\": true, \"liked\": false").toByteArray())) {
            val commit = marker(markerFor(bad))
            reject(Stage.CATALOG) { CloudV1.readCatalog(commit, bad) }
        }
    }
}
