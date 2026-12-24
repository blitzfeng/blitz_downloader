package com.blitz.downloader.cloud

import com.blitz.core.cloud.CloudV1
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class PublicCompatibilityTest {
    private fun sample(name: String) = File("../docs/cloud-v1/$name.json").readBytes()

    private val commit = json.fromJson(sample("commit").decodeToString(), Commit::class.java)
    private val original = sample("catalog")
    private val catalog = json.fromJson(original.decodeToString(), Catalog::class.java)

    @Test fun originalAndReserializedPublicationRetainV1FieldsAndNulls() {
        val first = CloudV1.readCommit("demo", commit.name, sample("commit"))
        assertEquals(commit.publicPart, first)
        assertEquals(catalog, CloudV1.readCatalog(first, original))

        val output = json.toJson(catalog).toByteArray()
        assertEquals(JsonParser.parseString(original.decodeToString()), JsonParser.parseString(output.decodeToString()))
        val digest = output.inputStream().transfer()
        val updated = commit.copy(catalog = commit.catalog.copy(size = digest.size, sha256 = digest.sha256))
        updated.check()
        val serialized = json.toJson(updated)
        val fields = JsonParser.parseString(serialized).asJsonObject
        assertEquals(setOf("schemaVersion", "libraryId", "versionId", "sequence", "parentVersionId",
            "completedAt", "scope", "catalog", "database", "restore", "attachments", "keyId",
            "diagnosticImages", "inheritedAttachments", "tagBase"), fields.keySet())
        for (name in listOf("parentVersionId", "database", "restore", "keyId", "diagnosticImages",
            "inheritedAttachments", "tagBase")) assertTrue(fields[name].isJsonNull)
        val publicPart = CloudV1.readCommit("demo", updated.name, serialized.toByteArray())
        assertEquals(digest, publicPart.catalog.digest)
        assertEquals(catalog, CloudV1.readCatalog(publicPart, output))
    }

    @Test fun publicDataCannotAuthorizeInvalidPrivateReferences() {
        fun ref(path: String) = Ref("versions/v1/$path", 10, "a".repeat(64))
        val full = commit.copy(scope = Scope(true, true, false), database = ref("database.enc"),
            restore = ref("restore.enc"), keyId = "fixture")
        full.check()
        for (bad in listOf(
            commit.copy(scope = Scope(true, false, false)),
            full.copy(restore = null),
            full.copy(keyId = null),
            full.copy(attachments = listOf(ref("attachments/abc.enc").copy(path = "versions/v0/attachments/abc.enc"))),
            full.copy(inheritedAttachments = listOf(ref("attachments/abc.enc"))),
            full.copy(diagnosticImages = listOf(ref("image.jpg"))),
            full.copy(tagBase = full.fullBase())
        )) {
            val publicPart = CloudV1.readCommit("demo", bad.name, json.toJson(bad).toByteArray())
            assertEquals(catalog, CloudV1.readCatalog(publicPart, original))
            assertThrows(IllegalArgumentException::class.java) { bad.check() }
        }
    }

    @Test fun changedRestoreMappingStillFailsAfterPublicRead() {
        val verified = CloudV1.readCatalog(commit.publicPart, original)
        val map = json.fromJson(sample("restore-plain").decodeToString(), RestoreMap::class.java)
        map.check(commit, verified)
        val mapping = map.mappings.single()
        val changed = mapping.copy(files = mapping.files.reversed())
        assertThrows(IllegalArgumentException::class.java) {
            map.copy(mappings = listOf(changed)).check(commit, verified)
        }
        assertThrows(IllegalArgumentException::class.java) {
            map.copy(scope = Scope(false, true, false)).check(commit, verified)
        }
    }
}
