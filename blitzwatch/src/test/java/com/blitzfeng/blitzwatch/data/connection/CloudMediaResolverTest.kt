package com.blitzfeng.blitzwatch.data.connection

import com.google.gson.JsonParser
import com.blitz.core.cloud.CloudV1
import com.blitzfeng.blitzwatch.data.library.Baseline
import com.blitzfeng.blitzwatch.data.library.Counts
import com.blitzfeng.blitzwatch.data.library.Library
import okhttp3.mockwebserver.SocketPolicy
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest

internal class CloudMediaResolverTest : LocalSite() {
    private val resolver by lazy { CloudMediaResolver(api, session) }
    private val original = File("../docs/cloud-v1/commit.json").readText()
    private val catalog = File("../docs/cloud-v1/catalog.json").readText()
    private val path = "/v1/demo/versions/v1/catalog.json"
    private val marker = "/v1/demo/commits/1-v1.json"

    private fun page(vararg names: String, dirs: Boolean = true, total: Int = names.size) {
        val rows = names.joinToString { """{"name":"$it","is_dir":$dirs}""" }
        ok("""{"total":$total,"content":[$rows]}""")
    }

    private fun link(target: String) = ok("""{"is_dir":false,"raw_url":"p/disk$target?sign=temporary"}""")

    private fun file(target: String, bytes: String) {
        link(target)
        server.enqueue(MockResponse().setBody(bytes))
    }

    private fun oneLibrary(vararg markers: String) {
        page("v1")
        page("demo")
        page("commits")
        page(*markers, dirs = false)
    }

    @Test fun ambiguousNamesStopBothDiscoveryAndRefreshBeforeReadingAnyMarker() {
        for (name in listOf("1-other.json", "2-v1.json")) {
            oneLibrary(name, "1-v1.json")
            rejects(Problem.REVISION) { resolver.discover() }
            page(name, "1-v1.json", dirs = false)
            rejects(Problem.REVISION) { resolver.latest("demo") }
        }
        assertEquals(10, server.requestCount)
    }

    @Test fun authorizedOnlySameRevisionRepairSignatureRetryAndNoMedia() = runBlocking {
        val saved = SavedConnection(session, "demo")
        val repository = CloudConnectionRepository(object : ConnectionStore {
            override fun read() = saved
            override fun write(value: SavedConnection) = throw AssertionError()
        }, api)
        val commit = CloudV1.readCommit("demo", "1-v1.json", original.toByteArray())
        val counts = Counts(1, 1, 1, 1, 1)
        val library = Library("id", saved.scope, 1, "v1", commit.catalog.sha256, commit.catalog.size, 1, counts)
        val intact = Baseline(library, counts)
        val zero = Counts(0, 0, 0, 0, 0)
        assertFalse(Baseline(library.copy(counts = zero), zero).needsCatalog(commit))
        assertTrue(Baseline(null, null).needsCatalog(commit))
        assertTrue(intact.needsCatalog(commit.copy(sequence = 10, versionId = "new")))
        for (conflict in listOf(commit.copy(sequence = 2), commit.copy(versionId = "other"),
            commit.copy(catalog = commit.catalog.copy(sha256 = "0".repeat(64))),
            commit.copy(catalog = commit.catalog.copy(size = 1)))) {
            rejects(Problem.REVISION) { intact.needsCatalog(conflict) }
        }
        rejects(Problem.REVISION) { Baseline(library.copy(sequence = 10), counts).needsCatalog(commit) }
        rejects(Problem.UNLOCK) { repository.begin(saved.scope.copy(accountId = 100)) }
        assertEquals(0, server.requestCount)
        for (repair in listOf(false, true)) {
            identity()
            page("unrelated", dirs = false, total = 2)
            page("1-v1.json", dirs = false, total = 2)
            file(marker, original)
            if (repair) {
                link(path)
                server.enqueue(MockResponse().setResponseCode(403))
                file(path, catalog)
            }
            val base = if (repair) intact.copy(actual = counts.copy(assets = 0)) else intact
            val result = repository.begin(saved.scope).load(base::needsCatalog)
            if (repair) {
                assertEquals("10002", result?.videos?.single()?.item?.id)
                assertTrue(requireNotNull(result).videos.single().item.cloudOnly)
            } else {
                assertNull(result)
                assertEquals(5, server.requestCount)
            }
            assertEquals("/mount/path/api/me", server.takeRequest().path)
            repeat(2) {
                val request = server.takeRequest()
                val params = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                assertEquals("/v1/demo/commits", params.string("path"))
                assertEquals(false, params.boolean("refresh"))
                assertEquals(it + 1L, params.integer("page"))
            }
            for (target in if (repair) listOf(marker, path, path) else listOf(marker)) {
                assertEquals("""{"path":"$target"}""", server.takeRequest().body.readUtf8())
                assertEquals("/mount/path/p/disk$target?sign=temporary", server.takeRequest().path)
            }
        }
        assertEquals(14, server.requestCount)
    }

    @Test fun damagedNonVideoOversizeInterruptedAndNumericLatest() = runBlocking {
        page("2-old.json", "10-v1.json", dirs = false)
        file("/v1/demo/commits/10-v1.json", edition(10))
        val latest = resolver.latest("demo")
        assertEquals(10L, latest.sequence)
        val broken = catalog.replace("\"a1\",\n      \"tagKeys\"", "\"xx\",\n      \"tagKeys\"")
        assertNotEquals(catalog, broken)
        val sha = MessageDigest.getInstance("SHA-256").digest(broken.toByteArray()).joinToString("") { "%02x".format(it) }
        file(path, broken)
        rejects(Problem.DAMAGED) { resolver.read(latest.copy(catalog = latest.catalog.copy(sha256 = sha))) }
        page("1-v1.json", dirs = false)
        file(marker, original.replace("2172", "16777217"))
        rejects(Problem.DAMAGED) { resolver.latest("demo") }
        link(path)
        server.enqueue(MockResponse().setBody(catalog).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        rejects(Problem.NETWORK) { resolver.read(latest) }
    }

    @Test fun exactSignedResourceAndPrefix() {
        val valid = "${site}d/other/%E4%B8%AD$path?sign=ok"
        assertEquals(valid, site.signedFile(valid, path).toString())
        site.signedFile("/mount/path/p$path?sign=a", path)
        for (raw in listOf(
            "https://elsewhere.test/mount/path/p$path?sign=a", "https://localhost/mount/path/p$path?sign=a",
            "http://localhost:${server.port}/mount/path/d$path?sign=a", "/p$path?sign=a",
            "/mount/pathX/p$path?sign=a", "d$path", "d$path?sign=", "d$path?sign=+",
            "d$path?sign=a&sign=b", "d$path?sign=a#x", "p/xx${path.drop(1)}?sign=a",
            "d/a/../x$path?sign=a", "d/%252f$path?sign=a", "d/%5C$path?sign=a",
            "p/v1/wrong/versions/v1/catalog.json?sign=a", "p$path/other?sign=a",
            "x$path?sign=a", valid.replace("https://", "https://u@"),
        )) rejects(Problem.SIGNATURE) { site.signedFile(raw, path) }
        for (forbidden in listOf("database", "media/x.mp4", "restore.json", "attachments/x", "../demo")) {
            rejects(Problem.SIGNATURE) { api.file(session, "/v1/demo/$forbidden", 10) }
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun signatureRetryNeverForwardsTokenOrChangesTarget() = runBlocking {
        for (code in listOf(401, 403)) {
            link(path)
            server.enqueue(MockResponse().setResponseCode(code))
        }
        rejects(Problem.SIGN_EXPIRED) { api.file(session, path, 10) }
        assertEquals(4, server.requestCount)
        repeat(2) {
            val get = server.takeRequest()
            assertEquals("/mount/path/api/fs/get", get.path)
            assertEquals("POST", get.method)
            assertEquals("""{"path":"$path"}""", get.body.readUtf8())
            assertTrue(get.getHeader("Authorization") == secret)
            val file = server.takeRequest()
            assertEquals("GET", file.method)
            assertEquals("/mount/path/p/disk$path?sign=temporary", file.path)
            assertNull(file.getHeader("Authorization"))
        }
        link(path)
        server.enqueue(MockResponse().setResponseCode(401))
        file(path, "ok")
        assertEquals("ok", api.file(session, path, 10).decodeToString())
    }

    @Test fun emptyIncompleteAndFailedListingsAreDifferent() {
        page()
        rejects(Problem.EMPTY) { resolver.discover() }
        ok("""{"total":0,"content":null}""")
        rejects(Problem.EMPTY) { resolver.discover() }
        page("v1")
        page("..", "invalid/name", "unfinished")
        page("versions")
        rejects(Problem.EMPTY) { resolver.discover() }
        for (mode in 0..5) {
            page("v1", total = 2)
            when (mode) {
                0 -> page("v1", total = 2)
                1 -> page(total = 2)
                2 -> page("d", total = 3)
                3 -> page("a", "b", total = 2)
                4 -> error(403)
                5 -> server.enqueue(MockResponse().setResponseCode(503))
            }
            rejects(when (mode) {
                4 -> Problem.DENIED
                5 -> Problem.NETWORK
                else -> Problem.PAGING
            }) { resolver.discover() }
        }
    }

    @Test fun multipleLibrariesWaitForSelectionAndReadOnlyChosenCatalog() = runBlocking {
        page("other", total = 2)
        page("v1", total = 2)
        page("demo", total = 2)
        page("second", total = 2)
        page("commits")
        page("1-v1.json", "../2-v2.json", dirs = false)
        file(marker, original)
        page("commits")
        page("1-v1.json", dirs = false)
        file(marker.replace("demo", "second"), original.replace("demo", "second"))
        val candidates = resolver.discover()
        assertEquals(listOf("demo", "second"), candidates.map { it.publication.libraryId })
        assertEquals(12, server.requestCount)
        repeat(12) { index ->
            val request = server.takeRequest()
            if (index < 6 || index in 8..9) {
                assertEquals("POST", request.method)
                assertEquals("/mount/path/api/fs/list", request.path)
                val params = JsonParser.parseString(request.body.readUtf8()).asJsonObject
                assertEquals(200L, params.integer("per_page"))
                assertEquals(false, params.boolean("refresh"))
                assertEquals(if (index == 1 || index == 3) 2L else 1L, params.integer("page"))
                assertTrue(request.getHeader("Authorization") == secret)
            }
        }
        repeat(2) {
            file(path, catalog)
            assertEquals(1700000000000L, resolver.verify(candidates.first()).completedAt)
            assertEquals("""{"path":"$path"}""", server.takeRequest().body.readUtf8())
            assertNull(server.takeRequest().getHeader("Authorization"))
        }
    }

    private fun edition(n: Int) = original.replace("\"sequence\": 1", "\"sequence\": $n")
        .replace("\"parentVersionId\": null", """"parentVersionId": "prev"""")
        .replace("1700000000000", "${1700000000000L + n}")

    @Test fun numericSequenceAndExplicitFallbackOnlyForDamage() = runBlocking {
        oneLibrary("2-v2.json", "10-v1.json")
        file("/v1/demo/commits/10-v1.json", edition(10))
        val candidate = resolver.discover().single()
        assertEquals(10L, candidate.publication.sequence)
        error(401)
        rejects(Problem.EXPIRED) { resolver.verify(candidate) }
        link(path)
        server.enqueue(MockResponse().setResponseCode(503))
        rejects(Problem.NETWORK) { resolver.verify(candidate) }
        error(404)
        rejects(Problem.MISSING) { resolver.verify(candidate) }
        assertEquals(10, server.requestCount)
        file(path, catalog.replace("demo", "xxxx"))
        val older = catalog.replace("v1", "v2")
        val sha = MessageDigest.getInstance("SHA-256").digest(older.toByteArray()).joinToString("") { "%02x".format(it) }
        file("/v1/demo/commits/2-v2.json", edition(2).replace("v1", "v2").replace(Regex("[0-9a-f]{64}"), sha))
        file(path.replace("versions/v1", "versions/v2"), older)
        assertEquals(Publication("demo", 1700000000002L, 2L, true), resolver.verify(candidate))
    }

    @Test fun largeMarkerExtensionDoesNotCauseFallback() = runBlocking {
        oneLibrary("1-v1.json")
        val extension = "x".repeat(2 * 1024 * 1024 + 1)
        file(marker, original.replaceFirst("{", """{"extension":"$extension","""))
        val latest = resolver.discover().single()
        file(path, catalog)
        assertFalse(resolver.verify(latest).fallback)
    }

    @Test fun invalidMarkersAndBrokenCatalogsNeverPass() = runBlocking {
        oneLibrary("1-v1.json")
        file(marker, original.replace("demo", "other"))
        rejects(Problem.DAMAGED) { resolver.discover() }
        for (bad in listOf(catalog.replace("demo", "fake"), catalog.replace("\"authorKey\": \"a2\"", "\"authorKey\": \"xx\""))) {
            assertNotEquals(catalog, bad)
            val digest = MessageDigest.getInstance("SHA-256").digest(bad.toByteArray()).joinToString("") { "%02x".format(it) }
            oneLibrary("1-v1.json")
            file(marker, original.replace(Regex("[0-9a-f]{64}"), digest))
            val selected = resolver.discover().single()
            file(path, bad)
            rejects(Problem.DAMAGED) { resolver.verify(selected) }
        }
        oneLibrary("10-vx.json", "1-v1.json")
        file("/v1/demo/commits/10-vx.json", "bad")
        file(marker, original)
        val old = resolver.discover().single()
        link(path)
        server.enqueue(MockResponse().setChunkedBody(catalog + "x", 128))
        rejects(Problem.DAMAGED) { resolver.verify(old) }
        file(path, catalog)
        assertTrue(resolver.verify(old).fallback)
    }
}
