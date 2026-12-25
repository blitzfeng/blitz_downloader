package com.blitzfeng.blitzwatch

import com.blitzfeng.blitzwatch.data.library.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class ViewingTest {
    @Test fun largeRoundReopenRollbackAndClear() = runBlocking {
        LibraryFixture().use { f ->
            val revision = f.apply(Sample(10_000)).library.revision
            val other = f.apply(Sample(2), demo.copy(accountId = 8)).library.revision
            val id = revision.localId
            var state = LibraryState(demo, revision = revision)
            val store = ViewingStore({ f.db }) { state }
            val ids = f.db.orderedIds(revision, VideoQuery())!!
            val round = Round("全部短视频", ids, ids.reversed(), true)
            val asset = f.db.film(revision, "00")!!.asset
            val point = PlaybackPoint(id, RECENT, round.key, round.source, true, "00", asset.sha256,
                asset.size, round.ids.indexOf("00"), 10000, 2, 8000, PlayIntent.PAUSED, 100)
            val token = store.begin()
            assertTrue(store.record(token, 0, point, round).await())
            f.reopen()
            val restored = store.restore(point, 0)!!
            assertEquals(ids, restored.original)
            assertEquals(ids.reversed(), restored.ids)
            assertEquals(point, f.db.viewing().point(id))
            val sql = f.db.openHelper.writableDatabase
            sql.execSQL("""CREATE TRIGGER reject BEFORE INSERT ON playback_queue_items
                WHEN NEW.ordinal = 1 BEGIN SELECT RAISE(ABORT,'test'); END""")
            val later = point.copy(positionMs = 9000)
            assertTrue(store.record(token, 0, later, round).await())
            val changed = Round("新队列", ids, round.ids, true)
            assertTrue(runCatching { store.record(token, 0, point.copy(roundId = changed.key), changed).await() }.isFailure)
            assertEquals(round.ids, store.restore(later, 0)!!.ids)
            assertEquals(9000L, store.history(id).first().single().positionMs)
            sql.execSQL("DROP TRIGGER reject")
            state = LibraryState(other.scope, revision = other, session = 1)
            assertNull(store.restore(later, 0))
            assertFalse(store.record(token, 0, point, round).await())
            assertFalse(store.clear(id, 1, true).await())
            val small = Round("筛选结果", listOf("00"), listOf("00"), false)
            val second = point.copy(localId = other.localId, total = 1, ordinal = 0,
                source = small.source, shuffled = false, roundId = small.key)
            assertTrue(store.record(store.begin(), 1, second, small).await())
            state = LibraryState(demo, revision = revision, session = 2)
            assertFalse(store.record(token, 2, point, round).await())
            assertTrue(store.clear(id, 2, false).await())
            assertEquals(later, f.db.viewing().point(id))
            assertTrue(store.history(id).first().isEmpty())
            val stale = store.begin()
            assertTrue(store.clear(id, 2, true).await())
            assertFalse(store.record(stale, 2, later, round).await())
            f.reopen()
            assertNull(f.db.viewing().point(id))
            assertTrue(f.db.viewing().rows(id, RECENT).isEmpty())
            assertEquals(1, store.watchedCount(id).first())
            assertEquals(second, f.db.viewing().point(other.localId))
            assertNull(store.observe(other.localId).first())
            assertTrue(store.history(other.localId).first().isEmpty())
            assertNull(store.card(other.localId, "00"))
            state = LibraryState(other.scope, revision = other, session = 3)
            assertEquals("00", store.history(other.localId).first().single().videoId)
        }
    }
}
