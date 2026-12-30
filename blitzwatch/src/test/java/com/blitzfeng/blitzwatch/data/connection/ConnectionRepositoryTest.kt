package com.blitzfeng.blitzwatch.data.connection

import com.blitzfeng.blitzwatch.data.library.Asset
import com.blitzfeng.blitzwatch.playback.videoKey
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

    @Test fun personalVpsSelectionDoesNotCopyTokenOrReplaceManualConnection() = runBlocking {
        val manual = SavedConnection(session, "manual")
        stored = manual
        var selected: SavedConnection? = null
        val selection = object : ConnectionStore {
            override fun read() = selected
            override fun write(value: SavedConnection) { selected = value }
        }
        var active: Session? = session
        val repository = CloudConnectionRepository(store, api, selection) { active }
        assertEquals(RestoredConnection(null, site.toString()), repository.resume())
        identity()
        ok("""{"total":0,"content":[]}""")
        rejects(Problem.EMPTY) { repository.personal().discover() }
        assertEquals("/mount/path/api/me", server.takeRequest().path)
        assertNull(repository.restore())
        identity()
        publish()
        val check = repository.personal()
        val verified = check.verify(check.discover().single().libraryId)
        verified.save()
        assertNotEquals(secret, selected?.session?.token)
        assertEquals(verified.scope, repository.resume().saved)
        assertSame(manual, stored)
        val request = repository.begin(verified.scope)
        identity()
        val playlists = repository.playlistSession(verified.scope)
        active = Session(site, 43, "second")
        assertNull(repository.resume().saved)
        rejects(Problem.UNLOCK) { verified.save() }
        rejects(Problem.UNLOCK) { request.commitIfCurrent { throw AssertionError() } }
        rejects(Problem.UNLOCK) { playlists.guard { throw AssertionError() } }
        rejects(Problem.UNLOCK) { repository.begin(verified.scope) }
        active = null
        assertEquals(RestoredConnection(manual.scope), repository.resume())
        assertSame(manual, stored)
    }

    @Test fun brokenPersonalStorageCannotFallBackToManualConnection() {
        stored = SavedConnection(session, "manual")
        val repository = CloudConnectionRepository(store, api) { throw IOException(secret) }
        rejects(Problem.UNLOCK) { repository.resume() }
        rejects(Problem.UNLOCK) { repository.begin(requireNotNull(stored).scope) }
        rejects(Problem.UNLOCK) { repository.login(site.toString(), "reader", secret) }
        assertEquals(0, server.requestCount)
    }

    @Test fun personalHomeScopeSeparatesManualAndOtherIdentitiesEvenWhenIdsMatch() {
        val home = HomeAccount.personal(session, "https://vps.test/", "home")
        val video = Asset("local", "fixture", "video", "path", "abc", 42)
        for (id in listOf(HomeSource.Media.libraryId, HomeSource.Collections.libraryId, "short:demo")) {
            val scope = home.scope(id)
            assertFalse(scope.site.contains(secret))
            HomeAccount.personal(Session(site, 42, "renewed"), "https://vps.test/", "home").requireScope(scope)
            for (other in listOf(
                HomeAccount(session),
                HomeAccount.personal(session, "https://elsewhere.test/", "home"),
                HomeAccount.personal(session, "https://vps.test/", "other"),
                HomeAccount.personal(Session(site, 43, secret), "https://vps.test/", "home"),
            )) {
                rejects(Problem.UNLOCK) { other.requireScope(scope) }
                rejects(Problem.UNLOCK) { home.requireIdentity(other) }
                assertNotEquals(scope, other.scope(id))
                assertNotEquals(videoKey(scope, video), videoKey(other.scope(id), video))
            }
        }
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
