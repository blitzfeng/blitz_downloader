package com.blitzfeng.blitzwatch.data.connection

import com.blitzfeng.blitzwatch.data.library.Asset
import com.blitzfeng.blitzwatch.data.library.Baseline
import com.blitzfeng.blitzwatch.data.library.Counts
import com.blitzfeng.blitzwatch.data.library.HomeRevision
import com.blitzfeng.blitzwatch.data.library.Library
import com.blitzfeng.blitzwatch.playback.videoKey
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

internal class ShortLibraryTest : LocalSite() {
    private val root get() = Session(site.newBuilder().encodedPath("/").build(), 42, secret)
    private val resolver get() = CloudMediaResolver(api, root, homeShort = true)
    private val scope get() = LibraryScope(root.site.toString(), 42, "short:demo")
    private val marker = File("../docs/cloud-v1/commit.json").readText()
    private val catalog = File("../docs/cloud-v1/catalog.json").readText()
    private val base = "/BlitzDownloader/v1/demo"
    private val commit = "$base/commits/1-v1.json"
    private val index = "$base/versions/v1/catalog.json"

    private fun page(name: String, dir: Boolean = true) =
        ok("""{"total":1,"content":[{"name":"$name","is_dir":$dir}]}""")

    private fun file(path: String, data: String) {
        ok("""{"is_dir":false,"raw_url":"/p$path?sign=$secret"}""")
        server.enqueue(MockResponse().setBody(data))
    }

    @Test fun videoOnlyAccountCanLoginAndNeverRefreshesDirectoryCache() = runBlocking {
        error(404)
        page("demo")
        page("commits")
        page("1-v1.json", false)
        file(commit, marker)
        api.checkHomeAccess(root)
        for (path in listOf("/.blitz/indexes", "/BlitzDownloader/v1", base, "$base/commits")) {
            val request = server.takeRequest()
            assertEquals("/api/fs/list", request.path)
            val params = parseResponse(request.body.readByteArray())
            assertEquals(path, params.string("path"))
            assertEquals(false, params.boolean("refresh"))
        }
        assertEquals(commit, parseResponse(server.takeRequest().body.readByteArray()).string("path"))
        assertNull(server.takeRequest().getHeader("Authorization"))
        page("collections")
        api.checkHomeAccess(root)
        assertEquals(7, server.requestCount)
    }

    @Test fun selectedLibraryReadsPublicCatalogAndUsesScopedBaseline() = runBlocking {
        page("1-v1.json", false)
        file(commit, marker)
        file(index, catalog)
        val edition = requireNotNull(resolver.shortCatalog("demo") { true })
        assertEquals("demo", edition.commit.libraryId)
        assertEquals("10002", edition.videos.single().item.id)
        val counts = Counts(1, 1, 0, 0, 1)
        val ref = edition.commit.catalog
        val previous = Baseline(Library("local", scope, 1, "v1", ref.sha256, ref.size, 1, counts), counts)
        page("1-v1.json", false)
        file(commit, marker)
        assertNull(resolver.shortCatalog("demo", previous::needsCatalog))
        assertEquals(8, server.requestCount)
        rejects(Problem.REVISION) { previous.needsCatalog(edition.commit.copy(libraryId = "other")) }
        assertEquals("demo", scope.shortLibraryId)
        assertNull(scope.copy(libraryId = "demo").shortLibraryId)
        assertNull(scope.copy(libraryId = "short:../demo").shortLibraryId)
        val asset = Asset("local", "id", "video", "clip.mp4", "a".repeat(64), 10)
        assertNotEquals(videoKey(scope, asset), videoKey(scope.copy(libraryId = "demo"), asset))
    }

    @Test fun invalidSignedPrefixAndPrivateAssetsAreRejected() {
        rejects(Problem.SIGNATURE) { resolver.shortCatalog("../demo") { true } }
        val revision = HomeRevision(scope, "local", 1, "v1", "a".repeat(64), 1)
        val file = Asset("local", "id", "video", "versions/v1/private.mp4", "a".repeat(64), 10)
        rejects(Problem.SIGNATURE) { file.checkCloudVideo(revision) }
        assertEquals(0, server.requestCount)
        for (bad in listOf("/d/v1/demo/commits/1-v1.json", "/d/other$commit", "https://other.invalid/p$commit")) {
            page("1-v1.json", false)
            ok("""{"is_dir":false,"raw_url":"$bad?sign=$secret"}""")
            rejects(Problem.SIGNATURE) { resolver.shortCatalog("demo") { true } }
        }
        assertEquals(6, server.requestCount)
    }

    @Test fun emptyDirectoryIsDistinctFromCorruptPublication() {
        ok("""{"total":0,"content":null}""")
        rejects(Problem.EMPTY) { api.shortLibraryIds(root) }
        error(404)
        rejects(Problem.EMPTY) { api.shortLibraryIds(root) }
        page("1-v1.json", false)
        file(commit, marker.replace("demo", "other"))
        rejects(Problem.DAMAGED) { resolver.shortCatalog("demo") { true } }
        page("1-v1.json", false)
        file(commit, marker)
        file(index, "$catalog ")
        rejects(Problem.DAMAGED) { resolver.shortCatalog("demo") { true } }
    }

    @Test fun cancellationStopsDiscoveryWithoutStartingCatalogRead() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val pending = async(Dispatchers.IO) { api.shortLibraryIds(root) }
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        withTimeout(2000) { pending.cancelAndJoin() }
        assertTrue(pending.isCancelled)
        assertEquals(1, server.requestCount)
    }
}
