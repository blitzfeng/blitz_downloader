package com.blitzfeng.blitzwatch

import androidx.room.withTransaction
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

internal class LibraryWorkflowTest {
    @Test fun queuedQueriesCannotReturnAfterSwitchingAwayAndBack() = runBlocking {
        LibraryFixture().use { fixture ->
            val other = demo.copy(accountId = 8)
            val old = fixture.apply(Sample(90)).library.revision
            val next = fixture.apply(Sample(12), other).library.revision
            val repo = MediaLibraryRepository(this, { fixture.db }, { error("本机读取不应联网") }) { false }
            suspend fun activate(scope: LibraryScope) = withContext(Dispatchers.Main) { repo.activate(scope, false) }
            activate(demo)
            val initial = withTimeout(15000) { repo.state.first { it.revision == old } }
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val transaction = launch {
                fixture.db.withTransaction {
                    entered.complete(Unit)
                    resume.await()
                }
            }
            entered.await()
            val query = VideoQuery(author = "0")
            val page = async(start = CoroutineStart.UNDISPATCHED) { repo.window(old, 48, null, query) }
            val preview = async(start = CoroutineStart.UNDISPATCHED) { repo.preview(old, query) }
            val authors = async(start = CoroutineStart.UNDISPATCHED) { repo.candidates(old, query, Facet.AUTHOR) }
            val ids = async(start = CoroutineStart.UNDISPATCHED) { repo.orderedIds(old, query) }
            try {
                activate(other)
                activate(demo)
            } finally {
                resume.complete(Unit)
            }
            transaction.join()
            val current = withTimeout(15000) { repo.state.first { it.revision == old } }
            assertNotEquals(initial.session, current.session)
            assertNull(page.await())
            assertNull(preview.await())
            assertNull(authors.await())
            assertNull(ids.await())
            assertEquals(45, repo.preview(old, query))
            activate(other)
            withTimeout(15000) { repo.state.first { it.revision == next } }
            assertNull(repo.orderedIds(old, query))
            assertEquals(6, repo.orderedIds(next, query)!!.size)
        }
    }

    @Test fun upgradeRetryCoalescingOfflineAndLateResponse() = runBlocking {
        LibraryFixture().use { fixture ->
            val requests = AtomicInteger()
            var startup = true
            var problem: Problem? = Problem.NETWORK
            var gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val other = demo.copy(accountId = 8)
            val repo = MediaLibraryRepository(this, { fixture.db }, { scope ->
                val order = requests.incrementAndGet()
                entered.complete(Unit)
                val wait = gate
                withContext(NonCancellable) { wait.await() }
                problem?.let { fail(it) }
                LibraryRequest(scope, Sample(order, order).decode(), { error("不应发出网络请求") }) { it() }
            }) { startup }
            suspend fun activate(scope: LibraryScope?, saved: Boolean = false) =
                withContext(Dispatchers.Main) { repo.activate(scope, saved) }
            suspend fun manual() = withContext(Dispatchers.Main) { repo.refresh() }
            suspend fun waitFor(test: (LibraryState) -> Boolean) =
                withTimeout(15000) { repo.state.first(test) }
            activate(null)
            manual()
            assertEquals(0, requests.get())
            activate(demo)
            withTimeout(15000) { entered.await() }
            assertTrue(repo.state.value.checking)
            repeat(4) { manual() }
            gate.complete(Unit)
            waitFor { it.problem == Problem.NETWORK }
            assertEquals(1, requests.get())
            assertNull(fixture.dao.find(demo))
            problem = null
            manual()
            assertEquals(0, waitFor { it.count == 2 }.added)
            fixture.reopen()
            startup = false
            activate(demo)
            waitFor { !it.busy && it.count == 2 }
            assertEquals(2, requests.get())
            problem = Problem.EXPIRED
            manual()
            assertEquals(2, waitFor { it.loginRequired }.count)
            assertEquals(2L, fixture.dao.find(demo)?.sequence)
            problem = null
            gate = CompletableDeferred()
            manual()
            withTimeout(15000) { while (requests.get() != 4) delay(5) }
            activate(other)
            assertNull(waitFor { !it.busy }.count)
            val old = gate
            gate = CompletableDeferred(Unit)
            activate(demo, saved = true)
            waitFor { it.count == 5 }
            old.complete(Unit)
            coroutineContext.job.children.toList().joinAll()
            assertEquals(5L, fixture.dao.find(demo)?.sequence)
            assertEquals(5, repo.state.value.count)
            assertNull(fixture.dao.find(other))
        }
    }

    @Test fun cancellationInsideTransactionRollsBackRowsAndRevision() = runBlocking {
        LibraryFixture().use { fixture ->
            fixture.apply(Sample(2))
            val previous = fixture.dao.baseline(demo)
            val changed = fixture.dao.compare(demo, previous, Sample(27, 2, title = "新").decode())
            val written = CompletableDeferred<Unit>()
            val transaction = launch {
                fixture.db.withTransaction {
                    fixture.db.commit(previous, changed)
                    assertEquals(2L, fixture.dao.find(demo)?.sequence)
                    written.complete(Unit)
                    awaitCancellation()
                }
            }
            withTimeout(15000) { written.await() }
            transaction.cancelAndJoin()
            fixture.reopen()
            assertEquals(previous, fixture.dao.baseline(demo))
            val id = requireNotNull(previous.library).localId
            assertEquals(2, fixture.dao.allVideos(id).size)
            assertEquals("合成短片0", fixture.dao.video(id, "00")?.title)
        }
    }
}
