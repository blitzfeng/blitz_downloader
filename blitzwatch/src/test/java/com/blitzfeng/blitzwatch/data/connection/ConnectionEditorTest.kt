package com.blitzfeng.blitzwatch.data.connection

import com.blitzfeng.blitzwatch.ui.ConnectionEditor
import com.blitzfeng.blitzwatch.ui.Step
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectionEditorTest {
    private val original = LibraryScope("https://local.test/a/", 1, "a")
    private val a = Publication("a", 10, 1, false)
    private val b = Publication("b", 20, 2, false)

    private inner class Fake : Connections, ConnectionCheck {
        var saved: LibraryScope? = original
        var choices = listOf(a, b)
        var personalSite: String? = null
        var personalChecks = 0
        var pause: CompletableDeferred<Unit>? = null
        var probe: suspend () -> String? = { null }
        var failWrite = false
        var saves = 0
        val reads = mutableListOf<String>()
        override val accountId = 1L
        override suspend fun restore() = saved
        override suspend fun resume() = RestoredConnection(saved, personalSite)
        override suspend fun personal(): ConnectionCheck {
            personalChecks++
            return this
        }
        override suspend fun login(site: String, username: String, password: String) = this
        override suspend fun recheck(saved: LibraryScope) = this
        override suspend fun discover() = choices
        override suspend fun verify(libraryId: String): VerifiedConnection {
            reads += libraryId
            val gate = pause
            if (gate != null) withContext(NonCancellable) { gate.await() }
            val next = original.copy(libraryId = libraryId)
            return VerifiedConnection(next, choices.single { it.libraryId == libraryId }, probe) {
                saves++
                if (failWrite) fail(Problem.STORAGE)
                saved = next
            }
        }
    }

    @Test fun personalReloadDropsManualDraftAndIgnoresLateVpsLibraryCheck() = runTest {
        val repo = Fake().apply { choices = listOf(a) }
        val active = mutableListOf<LibraryScope?>()
        val editor = ConnectionEditor(this, repo) { scope, _ -> active += scope }
        runCurrent()
        editor.edit(username = "manual")
        editor.edit(password = "temporary")
        repo.saved = null
        repo.personalSite = original.site
        editor.reload()
        assertNull(active.last())
        runCurrent()
        assertTrue(editor.state.value.canTest)
        assertTrue(editor.state.value.password.isEmpty())
        assertTrue(editor.state.value.username.isEmpty())
        assertNull(editor.state.value.saved)
        val gate = CompletableDeferred<Unit>()
        repo.pause = gate
        editor.test()
        runCurrent()
        assertEquals(1, repo.personalChecks)
        assertEquals(Step.VERIFY, editor.state.value.step)
        repo.personalSite = null
        repo.saved = original
        editor.reload()
        gate.complete(Unit)
        runCurrent()
        editor.save()
        assertEquals(0, repo.saves)
        assertFalse(editor.state.value.canSave)
        assertNull(editor.state.value.personalSite)
        assertEquals(original, active.last())
    }

    @Test fun singleAutomaticAndEditsCancelEligibility() = runTest {
        val repo = Fake().apply { choices = listOf(a) }
        val editor = ConnectionEditor(this, repo)
        runCurrent()
        editor.test(true)
        runCurrent()
        assertTrue(editor.state.value.canSave)
        assertEquals(listOf("a"), repo.reads)
        editor.edit(password = "temporary")
        assertFalse(editor.state.value.toString().contains("temporary"))
        editor.save()
        editor.leave()
        assertEquals("", editor.state.value.password)
        assertEquals(0, repo.saves)
    }

    @Test fun changingEitherIdentityFieldRequiresFreshPassword() = runTest {
        val repo = Fake().apply { choices = listOf(a) }
        val editor = ConnectionEditor(this, repo)
        runCurrent()
        editor.edit(username = "reader")
        for (changeAddress in listOf(true, false)) {
            editor.edit(password = "temporary")
            editor.test()
            runCurrent()
            assertTrue(editor.state.value.canSave)
            if (changeAddress) editor.edit(address = "https://local.test/b/") else editor.edit(username = "next")
            assertEquals("", editor.state.value.password)
            assertFalse(editor.state.value.canTest)
            assertFalse(editor.state.value.canSave)
        }
    }

    @Test fun lateResultsCannotReenableSaveOrReplaceAnotherSelection() = runTest {
        val repo = Fake()
        val editor = ConnectionEditor(this, repo)
        runCurrent()
        editor.test(true)
        runCurrent()
        assertEquals(Step.CHOOSE, editor.state.value.step)
        assertTrue(repo.reads.isEmpty())
        val pending = CompletableDeferred<Unit>()
        repo.pause = pending
        editor.select("a")
        runCurrent()
        repo.pause = null
        editor.select("b")
        runCurrent()
        pending.complete(Unit)
        runCurrent()
        assertEquals(b, editor.state.value.verified)
        editor.select("a")
        runCurrent()
        assertEquals(listOf("a","b","a"), repo.reads)
        for (leaving in listOf(false, true)) {
            val late = CompletableDeferred<Unit>()
            repo.pause = late
            editor.test(true)
            runCurrent()
            editor.select("b")
            runCurrent()
            if (leaving) editor.leave() else editor.edit(username = "updated")
            late.complete(Unit)
            runCurrent()
            editor.save()
            assertFalse(editor.state.value.canSave)
            assertEquals(0, repo.saves)
        }
    }

    @Test fun switchRequiresConfirmationAndWriteFailureKeepsOriginal() = runTest {
        val repo = Fake()
        val editor = ConnectionEditor(this, repo)
        runCurrent()
        editor.test(true)
        runCurrent()
        editor.select("b")
        runCurrent()
        editor.save(true)
        editor.save()
        assertEquals(Step.CONFIRM, editor.state.value.step)
        editor.cancelConfirmation()
        assertEquals(0, repo.saves)
        editor.save()
        repo.failWrite = true
        editor.save(true)
        editor.save(true)
        editor.edit(username = "ignored")
        runCurrent()
        assertEquals(1, repo.saves)
        assertEquals(original, repo.saved)
        assertEquals(original, editor.state.value.saved)
        assertEquals(Problem.STORAGE, editor.state.value.problem)
        repo.failWrite = false
        editor.save()
        editor.save(true)
        runCurrent()
        assertEquals(2, repo.saves)
        assertEquals("b", editor.state.value.saved?.libraryId)
    }

    @Test fun independentProbeResultsAllowVideoSaveAndLateProbeIsIgnored() = runTest {
        for (status in listOf("列表可读写", "列表只读", SyncIssue.DENIED.hint, SyncIssue.MISSING.hint, SyncIssue.TIMEOUT.hint)) {
            val repo = Fake().apply { choices = listOf(a); probe = { status } }
            val editor = ConnectionEditor(this, repo)
            runCurrent()
            editor.test(true)
            runCurrent()
            assertEquals(status, editor.state.value.permission)
            assertTrue(editor.state.value.canSave)
            assertEquals(0, repo.saves)
            editor.save()
            runCurrent()
            assertEquals(1, repo.saves)
        }
        val repo = Fake()
        val editor = ConnectionEditor(this, repo)
        runCurrent()
        editor.test(true)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        repo.probe = { withContext(NonCancellable) { gate.await(); "列表可读写" } }
        editor.select("a")
        runCurrent()
        repo.probe = { "列表只读" }
        editor.select("b")
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals("b", editor.state.value.selected)
        assertEquals("列表只读", editor.state.value.permission)
    }
}
