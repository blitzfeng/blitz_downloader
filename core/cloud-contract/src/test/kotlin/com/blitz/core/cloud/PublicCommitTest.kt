package com.blitz.core.cloud

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test

class PublicCommitTest {
    private fun reject(bytes: ByteArray, library: String = "demo", name: String = "1-v1.json") {
        val error = assertThrows(InvalidPublication::class.java) {
            CloudV1.readCommit(library, name, bytes)
        }
        assertEquals(InvalidPublication.Stage.COMMIT, error.stage)
        assertNull(error.cause)
        assertEquals("COMMIT", error.message)
    }

    @Test fun originalAndExtendedMarkersExposeOnlyPublicFields() {
        val first = marker()
        assertEquals(PublicCommit(1, "demo", "v1", 1, null, 1_700_000_000_000,
            Ref("versions/v1/catalog.json", 2172, "c13b0caf800a30833c5574a95c21584b059e356901ac9bc58e72ac6744ba7cec")), first)
        val extended = json("commit").apply {
            addProperty("keyId", "private-example")
            add("tagBase", json("commit"))
            add("future", json())
            getAsJsonObject("catalog").addProperty("extension", "ignored")
        }
        assertEquals(first, marker(extended.bytes()))
        assertFalse(marker(extended.bytes()).toString().contains("private-example"))
        val sequence = Long.MAX_VALUE - 1
        extended.addProperty("sequence", sequence)
        extended.addProperty("parentVersionId", "_A-0")
        val next = CloudV1.readCommit("demo", "$sequence-v1.json", extended.bytes())
        assertEquals(first.copy(sequence = sequence, parentVersionId = "_A-0"), next)
    }

    @Test fun identityPathAndParentAreChecked() {
        val original = fixture("commit")
        reject(original, library = "other")
        for (name in listOf("01-v1.json", "1-v2.json", "2-v1.json", "../1-v1.json", "1-v1.JSON")) {
            reject(original, name = name)
        }
        for (bad in listOf("", "v.1", "v/2", "你", "a".repeat(81))) {
            reject(json("commit").apply { addProperty("libraryId", bad) }.bytes(), library = bad)
            reject(json("commit").apply {
                addProperty("versionId", bad)
                getAsJsonObject("catalog").addProperty("path", "versions/$bad/catalog.json")
            }.bytes(), name = "1-$bad.json")
        }
        for (path in listOf("versions/v2/catalog.json", "/versions/v1/catalog.json", "versions/v1/../catalog.json")) {
            reject(json("commit").apply { getAsJsonObject("catalog").addProperty("path", path) }.bytes())
        }
        reject(json("commit").apply { addProperty("schemaVersion", 2) }.bytes())
        reject(json("commit").apply { addProperty("parentVersionId", "old") }.bytes())
        reject(json("commit").apply { addProperty("sequence", 2) }.bytes(), name = "2-v1.json")
        reject(json("commit").apply { addProperty("sequence", 2); remove("parentVersionId") }.bytes(), name = "2-v1.json")
        reject(json("commit").apply {
            addProperty("sequence", 2)
            addProperty("parentVersionId", "..")
        }.bytes(), name = "2-v1.json")
        for (n in listOf(-1L, 0L, Long.MAX_VALUE)) {
            reject(json("commit").apply {
                addProperty("sequence", n)
                addProperty("parentVersionId", "v0")
            }.bytes(), name = "$n-v1.json")
        }
        for (time in listOf(0, -1)) reject(json("commit").apply { addProperty("completedAt", time) }.bytes())
    }

    @Test fun requiredFieldsCannotBeMissingOrCoerced() {
        for (field in listOf("libraryId", "versionId", "parentVersionId", "sequence", "completedAt", "schemaVersion", "catalog")) {
            reject(json("commit").apply { remove(field) }.bytes())
            reject(json("commit").apply { addProperty(field, false) }.bytes())
        }
        for (field in listOf("path", "size", "sha256")) {
            reject(json("commit").apply { getAsJsonObject("catalog").remove(field) }.bytes())
        }
        reject(json("commit").apply { addProperty("sequence", "1") }.bytes())
        reject(json("commit").apply { addProperty("schemaVersion", 4_294_967_297L) }.bytes())
        reject(json("commit").apply { getAsJsonObject("catalog").addProperty("size", "2172") }.bytes())
        reject(json("commit").apply { getAsJsonObject("catalog").addProperty("size", -1) }.bytes())
        reject(json("commit").apply { getAsJsonObject("catalog").addProperty("sha256", "A".repeat(64)) }.bytes())
        reject(json("commit").apply { add("parentVersionId", JsonObject()) }.bytes())
        val text = json("commit").toString()
        for (value in listOf("9223372036854775808", "1700000000000.001", "true", "null")) {
            reject(text.replace("1700000000000", value).toByteArray())
        }
    }

    @Test fun malformedJsonNeverExposesPrivateData() {
        val text = json("commit").toString()
        reject(("{\"private-example\":false," + text.drop(1) + " garbage").toByteArray())
        reject(("{\"sequence\":0," + text.drop(1)).toByteArray())
        reject("{\"private-example\": [?".toByteArray())
        reject(text.replace("\"sequence\"", "'sequence'").toByteArray())
        reject(text.replace("null", "null/*private-example*/").toByteArray())
    }
}
