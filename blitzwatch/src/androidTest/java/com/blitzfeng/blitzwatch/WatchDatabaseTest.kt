package com.blitzfeng.blitzwatch

import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.connection.ConnectionFailure
import com.blitzfeng.blitzwatch.data.library.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class WatchDatabaseTest {
    @Test fun scopesLabelsUnknownDatesAndOrdering() = runBlocking {
        LibraryFixture().use { f ->
            val scopes = listOf(demo, demo.copy(libraryId = "other"), demo.copy(accountId = 8), demo.copy(site = "https://localhost/"))
            val ids = scopes.mapIndexed { n, scope ->
                f.apply(Sample(101, library = scope.libraryId, title = "范围$n"), scope).library.localId
            }
            assertEquals(4, ids.distinct().size)
            f.reopen()
            for ((n, scope) in scopes.withIndex()) {
                val id = requireNotNull(f.dao.find(scope)).localId
                assertEquals(ids[n], id)
                val video = requireNotNull(f.dao.video(id, "00"))
                assertTrue(video.cloudOnly)
                assertNull(video.publishedAtSec)
                assertNull(video.downloadedAtMs)
                assertEquals("范围${n}0", video.title)
                assertEquals(2, f.dao.resources(id, "00").size)
                assertEquals(listOf("同名", "同名"), f.dao.authors(id).map { it.name })
                assertEquals(listOf("同名", "同名"), f.dao.tags(id).map { it.name })
                assertEquals(51, f.dao.byAuthor(id, "0").size)
                assertEquals(50, f.dao.byTag(id, "1").size)
                assertEquals(listOf("0"), f.dao.tagKeys(id, "00"))
                for (order in VideoOrder.entries) {
                    val expected = f.dao.allVideos(id).sortedWith(compareByDescending<Video> {
                        when (order) {
                            VideoOrder.DOWNLOADED -> it.downloadedAtMs
                            VideoOrder.PUBLISHED -> it.publishedAtSec
                            VideoOrder.LIKES -> it.diggCount
                        }
                    }.thenByDescending { it.videoId }).map { it.videoId }
                    assertEquals(expected, f.dao.orderedIds(id, order))
                    assertEquals(expected, (0..100 step 50).flatMap { f.dao.page(id, order, it) }.map { it.videoId })
                }
            }
        }
    }

    @Test fun auditActualWritesRepairAndSoftRemoval() = runBlocking {
        LibraryFixture().use { f ->
            val first = f.apply(Sample(3))
            val id = first.library.localId
            assertEquals(0, first.added)
            val sql = f.db.openHelper.writableDatabase
            sql.execSQL("CREATE TABLE audit (name TEXT)")
            for (table in listOf("authors", "tags", "videos", "media_assets", "video_tags")) {
                for (op in listOf("INSERT", "UPDATE", "DELETE")) {
                    sql.execSQL("CREATE TRIGGER ${table}_$op AFTER $op ON $table BEGIN INSERT INTO audit VALUES ('$table'); END")
                }
            }
            fun audit() = sql.query("SELECT name FROM audit ORDER BY name").use {
                buildList { while (it.moveToNext()) add(it.getString(0)) }
            }
            f.apply(Sample(3, 2))
            assertTrue(audit().isEmpty())
            val tags = Sample(3, 3, tagName = "改名", swap = true)
            assertEquals(0, f.apply(tags).added)
            assertEquals(listOf("tags", "video_tags", "video_tags"), audit())
            assertEquals(listOf("1"), f.dao.tagKeys(id, "00"))
            sql.execSQL("DELETE FROM media_assets WHERE videoId='00'")
            sql.execSQL("DELETE FROM video_tags WHERE videoId='01'")
            assertFalse(f.dao.baseline(demo).complete)
            assertEquals(0, f.apply(tags).added)
            assertTrue(f.dao.baseline(demo).complete)
            assertEquals(25, f.apply(Sample(28, 10, title = "新标题", cover = false)).added)
            assertEquals("新标题0", f.dao.video(id, "00")?.title)
            assertEquals(1, f.dao.resources(id, "00").size)
            f.apply(Sample(0, 11))
            assertTrue(f.dao.baseline(demo).complete)
            assertEquals(0, f.dao.observeCount(id).first())
            assertEquals(28, f.dao.allVideos(id).size)
            assertNull(f.dao.video(id, "00"))
            assertTrue(f.dao.tags(id).isEmpty() && f.dao.authors(id).isEmpty())
            assertTrue(f.dao.byTag(id, "1").isEmpty() && f.dao.byAuthor(id, "0").isEmpty())
            assertTrue(f.dao.resources(id, "00").isEmpty())
            VideoOrder.entries.forEach { assertTrue(f.dao.orderedIds(id, it).isEmpty() && f.dao.page(id, it, 0).isEmpty()) }
            assertEquals(1, f.apply(Sample(1, 12)).added)
            assertEquals(28, f.dao.allVideos(id).size)
            assertNotNull(f.dao.video(id, "00"))
        }
    }

    @Test fun stalePlanAndMidTransactionFailureLeaveLastCompleteSnapshot() = runBlocking {
        LibraryFixture().use { f ->
            val id = f.apply(Sample(1)).library.localId
            val base = f.dao.baseline(demo)
            val older = f.dao.compare(demo, base, Sample(2, 2).decode())
            f.apply(Sample(3, 3))
            assertTrue(runCatching { f.db.commit(base, older) }.exceptionOrNull() is ConnectionFailure)
            val previous = f.dao.baseline(demo)
            f.db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_mid BEFORE INSERT ON media_assets BEGIN SELECT RAISE(ABORT,'rollback'); END"
            )
            assertTrue(runCatching { f.apply(Sample(30, 4, title = "中断")) }.isFailure)
            f.reopen()
            assertEquals(previous, f.dao.baseline(demo))
            assertEquals("合成短片0", f.dao.video(id, "00")?.title)
            assertEquals(3, f.dao.allVideos(id).size)
        }
    }

    @Test fun measureFullImportReopenAndPages() = runBlocking {
        for (count in listOf(3000, 5000, 10000)) LibraryFixture().use { f ->
            val sample = Sample(count)
            val running = AtomicBoolean(true)
            val runtime = Runtime.getRuntime()
            fun heap() = runtime.totalMemory() - runtime.freeMemory() + Debug.getNativeHeapAllocatedSize()
            val initial = heap()
            var peak = initial
            val sampler = thread {
                while (running.get()) {
                    peak = maxOf(peak, heap())
                    Thread.sleep(20)
                }
            }
            try {
                val start = SystemClock.elapsedRealtime()
                val id = f.apply(sample).library.localId
                val elapsed = SystemClock.elapsedRealtime() - start
                f.reopen()
                val before = SystemClock.elapsedRealtimeNanos()
                val local = requireNotNull(f.dao.find(demo))
                val page = f.dao.page(local.localId, VideoOrder.DOWNLOADED, 0)
                val firstUs = (SystemClock.elapsedRealtimeNanos() - before) / 1000
                assertEquals(50, page.size)
                assertEquals(count, f.dao.observeCount(id).first())
                assertTrue(f.dao.baseline(demo).complete)
                for (order in VideoOrder.entries) {
                    val ids = f.dao.orderedIds(id, order)
                    assertEquals(count, ids.size)
                    assertEquals(count, ids.distinct().size)
                    for (offset in ids.indices step 50) {
                        assertEquals(ids.subList(offset, offset + 50), f.dao.page(id, order, offset).map { it.videoId })
                    }
                }
                running.set(false)
                sampler.join()
                InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                    putString("stream", "\nP12 n=$count bytes=${sample.bytes.size} importMs=$elapsed firstUs=$firstUs initial=$initial peak=$peak\n")
                })
            } finally {
                running.set(false)
                sampler.join()
            }
        }
    }
}
