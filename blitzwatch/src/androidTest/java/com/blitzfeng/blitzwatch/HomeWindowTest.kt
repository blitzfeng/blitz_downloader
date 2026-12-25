package com.blitzfeng.blitzwatch

import android.os.Debug
import android.os.SystemClock
import android.util.Log
import com.blitzfeng.blitzwatch.data.library.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class HomeWindowTest {
    @Test fun tiesMissingDatesRemovalAndRevisionIsolation() = runBlocking {
        LibraryFixture().use { f ->
            val old = f.apply(Sample(311)).library.revision
            val ids = f.dao.orderedIds(old.localId, VideoOrder.DOWNLOADED)
            val first = requireNotNull(f.dao.video(old.localId, ids.first()))
            f.dao.writeVideos(listOf(first.copy(summary = "合成摘要")))
            f.reopen()
            val actual = mutableListOf<String>()
            for (i in ids.indices step HOME_PAGE_SIZE) {
                val page = requireNotNull(f.db.window(old, i))
                assertTrue(page.videos.size <= HOME_PAGE_SIZE * 3)
                for (j in i until minOf(i + HOME_PAGE_SIZE, ids.size)) {
                    actual.add(requireNotNull(page[j]).videoId)
                }
            }
            assertEquals(ids, actual)
            assertEquals(ids.size, actual.toSet().size)
            for (i in listOf(0, 47, 48, 180, ids.lastIndex)) {
                val page = requireNotNull(f.db.window(old, 0, ids[i]))
                assertEquals(i, page.position)
                val item = requireNotNull(page[i])
                assertEquals("同名", item.author)
                assertEquals("合成短片" + ids[i].drop(1), item.description)
                assertTrue(item.cover!!.path.endsWith(".jpg"))
            }
            val other = f.apply(Sample(0), demo.copy(accountId = 8)).library.revision
            assertTrue(f.db.window(other, 1)!!.videos.isEmpty())
            assertNull(f.db.window(old.copy(scope = other.scope), 0))
            val next = f.apply(Sample(53, 2, cover = false)).library.revision
            assertNull(f.db.window(old, 0))
            val page = f.db.window(next, 200, "0300")!!
            assertEquals(52, page.position)
            assertEquals("00", page[52]?.videoId)
            assertNull(page[52]?.publishedAtSec)
            assertNull(page[52]?.cover)
            assertEquals(ids.filter { it.drop(1).toInt() < 53 }, page.videos.map { it.videoId })
        }
    }

    @Test fun offlineWindowsAtThreeScales() = runBlocking {
        for (n in listOf(3000, 5000, 10000)) {
            LibraryFixture().use { f ->
                f.apply(Sample(n))
                f.reopen()
                Runtime.getRuntime().gc()
                val before = Debug.getPss()
                val start = SystemClock.elapsedRealtime()
                val revision = f.dao.baseline(demo).also { check(it.complete) }.library!!.revision
                val first = f.db.window(revision, 0)!!
                val initial = SystemClock.elapsedRealtime() - start
                val loaded = Debug.getPss()
                val seek = SystemClock.elapsedRealtime()
                val last = f.db.window(revision, n - 1)!!
                val end = SystemClock.elapsedRealtime() - seek
                val after = Debug.getPss()
                Log.i("P21Window", "n=$n firstMs=$initial lastMs=$end pssKiB=$before/$loaded/$after rows=${first.videos.size}/${last.videos.size}")
                assertEquals(n, revision.total)
                assertEquals(96, first.videos.size)
                assertTrue(last.videos.size <= 96)
                assertEquals("00", last[n - 1]?.videoId)
                assertEquals(first[0], f.db.window(revision, 0)!![0])
            }
        }
    }
}
