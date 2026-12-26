package com.blitzfeng.blitzwatch.data.connection

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import okhttp3.mockwebserver.MockResponse

internal class ConnectionRepositoryTest : LocalSite() {
    private var stored: SavedConnection? = null
    private var failWrite = false
    private val store = object : ConnectionStore {
        override fun read() = stored
        override fun write(value: SavedConnection) {
            if (failWrite) throw IOException(secret)
            stored = value
        }
    }
    private fun repo() = CloudConnectionRepository(store, api)

    private fun publish() {
        for (dir in listOf("v1", "demo", "commits")) {
            ok("""{"total":1,"content":[{"name":"$dir","is_dir":true}]}""")
        }
        ok("""{"total":1,"content":[{"name":"1-v1.json","is_dir":false}]}""")
        for ((target, source) in listOf("commits/1-v1" to "commit", "versions/v1/catalog" to "catalog")) {
            ok("""{"raw_url":"d/v1/demo/$target.json?sign=ok","is_dir":false}""")
            server.enqueue(MockResponse().setBody(File("../docs/cloud-v1/$source.json").readText()))
        }
    }

    @Test fun verifiedDataTransfersOnceOnlyAfterSaveAndOldRequestCannotSurviveABA() = runBlocking {
        val repository = repo()
        suspend fun save(prefix: String) {
            token()
            identity()
            publish()
            val check = repository.login(prefix, "reader", secret)
            val verified = check.verify(check.discover().single().libraryId)
            val before = server.requestCount
            verified.save()
            assertEquals("10002", repository.begin(verified.scope).load { true }?.videos?.single()?.item?.id)
            assertEquals(before, server.requestCount)
        }
        save(site.toString())
        val scope = requireNotNull(repository.restore())
        val pending = repository.begin(scope)
        identity()
        val lists = repository.playlistSession(scope)
        error(401)
        rejects(Problem.EXPIRED) { pending.load { true } }
        save("${site}other/")
        save(site.toString())
        assertEquals(scope, repository.restore())
        rejects(Problem.UNLOCK) { pending.commitIfCurrent { throw AssertionError() } }
        rejects(Problem.UNLOCK) { lists.guard { throw AssertionError() } }
        var committed = false
        repository.begin(scope).commitIfCurrent { committed = true }
        assertTrue(committed)
    }

    @Test fun savedIdentityIsRecheckedBeforeAnyDirectoryRequest() = runBlocking {
        stored = SavedConnection(session, "demo")
        val original = requireNotNull(repo().restore())
        identity(43)
        rejects(Problem.EXPIRED) { repo().recheck(original) }
        error(401)
        rejects(Problem.EXPIRED) { repo().recheck(original) }
        rejects(Problem.UNLOCK) { repo().recheck(original.copy(site = "${site}other/")) }
        assertEquals(2, server.requestCount)
        identity()
        publish()
        val checked = repo().recheck(original)
        assertEquals("demo", checked.discover().single().libraryId)
        assertEquals(original, checked.verify("demo").scope)
        assertEquals(original, repo().restore())
        repeat(3) { assertEquals("/mount/path/api/me", server.takeRequest().path) }
    }

    @Test fun loginVerifySaveOfflineRestoreAndFailedReplacement() = runBlocking {
        val repository = repo()
        suspend fun connect(prefix: String): VerifiedConnection {
            token()
            identity()
            publish()
            val check = repository.login(prefix, "reader", secret)
            return check.verify(check.discover().single().libraryId)
        }
        val first = connect(site.toString())
        assertNull(repository.restore())
        first.save()
        assertEquals(first.scope, repo().restore())
        error(401)
        rejects(Problem.LOGIN) { repo().login(site.toString(), "reader", secret) }
        val second = connect("${site}other")
        assertNotEquals(first.scope, second.scope)
        failWrite = true
        rejects(Problem.STORAGE) { second.save() }
        assertEquals(first.scope, repo().restore())
        failWrite = false
        second.save()
        assertEquals(second.scope, repo().restore())
    }

    @Test fun pairedCommitRechecksCancellationAndGenerationUnderLock() = runBlocking {
        val repository = repo()
        val input = com.blitzfeng.core.pairing.Candidate(site.toString(), "demo", "reader", secret)
        var allowed = false
        suspend fun prepare(): VerifiedConnection {
            token()
            identity()
            publish()
            val check = repository.pairedLogin(input) { allowed }
            return check.verify(check.discover().single { it.libraryId == input.libraryId }.libraryId)
        }
        val stale = prepare()
        rejects(Problem.UNLOCK) { stale.save() }
        assertNull(stored)
        allowed = true
        val current = prepare()
        current.save()
        rejects(Problem.UNLOCK) { stale.save() }
        val first = stored
        val replace = prepare()
        failWrite = true
        rejects(Problem.STORAGE) { replace.save() }
        assertSame(first, stored)
        assertEquals(current.scope, repo().restore())
    }
}
