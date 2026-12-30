package com.blitzfeng.blitzwatch.data.connection

import com.blitzfeng.blitzwatch.data.library.*
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

internal class PlaylistApiTest : LocalSite() {
    private val examples = JsonParser.parseString(File("../server/blitzwatch-server/http-v1.json").readText()).asJsonArray
    private val endpoint get() = PlaylistApi(client, session, "demo")
    private fun reply(body: String, status: Int = 200) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/json").setBody(body)
    private fun sample(i: Int) = examples[i].asJsonObject.getAsJsonObject("response").getAsJsonObject("body")

    @Test fun allSixteenFixtures() = runBlocking {
        assertEquals(16, examples.size())
        val service = PlaylistApi(client, Session(parseSite("https://localhost:${site.port}/files"), 42, secret), "demo")
        lateinit var access: PlaylistAccess
        examples.forEachIndexed { index, example ->
            val request = example.asJsonObject.getAsJsonObject("request")
            val path = request.string("path")
            server.enqueue(reply(sample(index).toString()))
            when {
                path.endsWith("access") -> access = service.access()
                path.endsWith("snapshot") -> service.snapshot(access)
                path.contains("changes?") -> service.changes(access, 0, 2)
                else -> {
                    val body = request.getAsJsonObject("body")
                    val op = PendingEdit(operationId = body.string("operationId"), localId = "private",
                        playlistId = body.string("playlistId"), baseVersion = body.integer("baseVersion"),
                        kind = body.string("kind"), name = body.get("name")?.asString, manual = body.integer("manual"))
                    service.post(access, op, body.getAsJsonArray("arguments").map {
                        with(it.asJsonObject) { EditArgument(op.operationId, string("videoId"), string("relation"),
                            integer("ordinal")?.toInt()) }
                    })
                }
            }
            val actual = server.takeRequest()
            assertEquals(path, actual.path)
            assertEquals(secret, actual.getHeader("Authorization"))
            assertEquals(request.string("method"), actual.method)
            if (actual.method == "POST") assertEquals(request.get("body"), JsonParser.parseString(actual.body.readUtf8()))
        }
    }

    @Test fun personalPlaylistRequiresOriginalLibraryAndDedicatedSpace() = runBlocking {
        val account = HomeAccount.personal(session, "https://coordinator.test/", "home")
        val scope = account.scope("short:demo")
        assertTrue(scope.personalShorts)
        assertFalse(scope.localPlaylists)
        assertTrue(HomeAccount(session).scope("short:demo").localPlaylists)
        assertFalse(account.scope("demo").personalShorts)
        assertFalse(account.scope(HomeSource.Collections.libraryId).personalShorts)
        val service = PlaylistApi(client, session, requireNotNull(scope.shortLibraryId), requiredSpace = "personal")
        fun access(space: String) = sample(0).deepCopy().apply { addProperty("spaceId", space) }
        server.enqueue(reply(access("personal").toString()))
        assertEquals("personal", service.access().space)
        assertEquals("/mount/path/watch-api/v1/libraries/demo/access", server.takeRequest().path)
        server.enqueue(reply(access("other").toString()))
        assertEquals(SyncIssue.SPACE, (runCatching { service.access() }.exceptionOrNull() as SyncFailure).issue)
    }

    @Test fun probeOnlyAndErrorsDoNotLeak() = runBlocking {
        for (write in listOf(true, false)) {
            server.enqueue(reply(sample(0).apply { addProperty("canEdit", write) }.toString()))
            assertTrue(endpoint.probe().contains(if (write) "可读写" else "只读"))
            val req = server.takeRequest()
            assertEquals("/mount/path/watch-api/v1/libraries/demo/access", req.path)
            assertEquals("GET", req.method)
        }
        for ((status, code, issue) in listOf(Triple(404,"",SyncIssue.MISSING), Triple(401,"login_required",SyncIssue.LOGIN),
            Triple(403,"forbidden",SyncIssue.DENIED), Triple(410,"expired",SyncIssue.EXPIRED),
            Triple(409,"operation_mismatch",SyncIssue.MISMATCH), Triple(409,"name_taken",SyncIssue.NAME),
            Triple(409,"resync_required",SyncIssue.RESYNC), Triple(400,"invalid_request",SyncIssue.INVALID),
            Triple(503,"identity_unavailable",SyncIssue.IDENTITY), Triple(413,"too_large",SyncIssue.LARGE),
            Triple(302,secret,SyncIssue.REDIRECT), Triple(503,secret,SyncIssue.RESPONSE))) {
            server.enqueue(reply("""{"code":"$code"}""", status).setHeader("Location", "/private"))
            assertEquals(issue.hint, endpoint.probe())
            assertEquals("/mount/path/watch-api/v1/libraries/demo/access", server.takeRequest().path)
        }
        for (bad in listOf("1.0", "-1", "9223372036854775808", "null", "true", "0,\"head\":1")) {
            server.enqueue(reply(sample(0).toString().replace("\"head\":0", "\"head\":$bad")))
            assertEquals(SyncIssue.RESPONSE.hint, endpoint.probe())
        }
    }

    @Test fun timeoutCancelAndLimit() = runBlocking {
        server.enqueue(reply("{}").setBodyDelay(500, TimeUnit.MILLISECONDS))
        val slow = PlaylistApi(client.newBuilder().readTimeout(100, TimeUnit.MILLISECONDS).build(), session, "demo")
        assertEquals(SyncIssue.TIMEOUT.hint, slow.probe())
        server.takeRequest()
        server.enqueue(reply("{}").setBodyDelay(500, TimeUnit.MILLISECONDS))
        val task = async(Dispatchers.IO) { endpoint.probe() }
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        task.cancelAndJoin()
        assertTrue(task.isCancelled)
        val op = PendingEdit(operationId = "x", localId = "l", playlistId = "p", baseVersion = null,
            kind = "create", name = "大".repeat(1400000))
        val failure = runCatching { endpoint.post(PlaylistAccess("s", "g", 0, true, ""), op, emptyList()) }
        assertEquals(SyncIssue.LARGE, (failure.exceptionOrNull() as SyncFailure).issue)
        assertEquals(2, server.requestCount)
    }

    @Test fun invalidPages() = runBlocking {
        val a = PlaylistAccess("s", "g", 8, true, "")
        for (data in listOf("""{"changes":[],"next":9,"hasMore":false}""",
            """{"changes":[],"next":8,"hasMore":true}""",
            """{"changes":[{"sequence":10}],"next":10,"hasMore":false}""",
            """{"changes":[{"sequence":8}],"next":8,"hasMore":false}""")) {
            server.enqueue(reply(data.replace("{\"changes", "{\"generation\":\"g\",\"changes")))
            assertTrue(runCatching { endpoint.changes(a, 8) }.exceptionOrNull() is SyncFailure)
        }
    }

    @Test fun snapshotRejectsImpossibleDeletionCyclesWithoutOverflow() = runBlocking {
        val access = PlaylistAccess("family", sample(0).string("generation"), 0, true, "")
        suspend fun cycle(version: Long, epoch: Long, deleted: Long?): Boolean {
            val data = sample(11).deepCopy()
            data.getAsJsonArray("playlists").first().asJsonObject.apply {
                addProperty("version", version)
                addProperty("deletionEpoch", epoch)
                addProperty("deletedAt", deleted)
            }
            server.enqueue(reply(data.toString()))
            return runCatching { endpoint.snapshot(access) }.isSuccess
        }
        assertFalse(cycle(2, 1, null))
        assertFalse(cycle(3, 2, 1))
        assertFalse(cycle(3, 0, 1))
        assertFalse(cycle(Long.MAX_VALUE, Long.MAX_VALUE, null))
        assertFalse(cycle(Long.MAX_VALUE, Long.MAX_VALUE / 2 + 1, 1))
        assertTrue(cycle(Long.MAX_VALUE, Long.MAX_VALUE / 2, null))
        assertTrue(cycle(Long.MAX_VALUE, Long.MAX_VALUE / 2, 1))
        assertTrue(cycle(2, 1, 1))
        assertTrue(cycle(3, 1, null))
    }
}
