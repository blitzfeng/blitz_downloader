package com.blitzfeng.blitzwatch.playback

import com.blitzfeng.blitzwatch.data.PlayCount
import com.blitzfeng.blitzwatch.data.connection.LibraryScope
import com.blitzfeng.blitzwatch.data.library.Asset
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class CachePolicyTest {
    private val ids = listOf("A", "B", "C", "D", "E", "F")

    @Test fun previewAndMoveShareRoundEvenAfterThreePasses() {
        for (shuffle in listOf(true, false)) for (seed in 1..32) {
            val q = PlaybackQueue.start(ids, "A", shuffle, true, random = Random(seed))!!
            repeat(18) {
                val next = q.preview(PlayCount())
                val current = q.turn
                assertNull(q.preview(PlayCount.unlimited))
                assertSame(current, q.turn)
                repeat(3) {
                    assertEquals(next, q.preview(PlayCount()))
                    q.complete(q.turn, PlayCount())
                }
                assertEquals(next, q.turn.id)
            }
        }
    }

    @Test fun modeChangesAndFiniteScanning() {
        val q = PlaybackQueue.start(ids, "F")!!
        assertNull(q.preview(PlayCount()))
        q.modes(true, true)
        val first = q.preview(PlayCount())
        assertEquals(first, q.candidates(true).first().id)
        q.modes(false, false)
        assertNull(q.preview(PlayCount()))
        assertFalse(q.candidates(true).any())
        assertNull(PlaybackQueue.start(listOf("A"), "A", true, true)!!.preview(PlayCount()))
        q.jump("C")
        q.modes(true, true)
        for (forward in listOf(true, false)) {
            val order = q.candidates(forward).map { it.id }.toList()
            assertEquals(ids.size, order.size)
            assertEquals(ids.toSet(), order.toSet())
            assertEquals("C", q.turn.id)
        }
    }

    @Test fun cacheIdentityAndReserve() {
        val scope = LibraryScope("https://localhost", 7, "demo")
        val a = Asset("local", "A", "video", "path", "abc", 42)
        val key = videoKey(scope, a)
        assertTrue(key.matches(Regex("[0-9a-f]{64}")))
        assertEquals(key, videoKey(scope, a.copy(path = "other", videoId = "B")))
        assertNotEquals(key, videoKey(scope.copy(accountId = 8), a))
        assertNotEquals(key, videoKey(scope.copy(site = "https://other"), a))
        assertNotEquals(key, videoKey(scope.copy(libraryId = "other"), a))
        assertNotEquals(key, videoKey(scope, a.copy(size = 43)))
        assertNotEquals(key, videoKey(scope, a.copy(sha256 = "new")))
        assertEquals(10 * GB, reserve(true))
        assertEquals(5 * GB, reserve(false))
    }

    @Test fun lowWaterAndHighWater() {
        var running = false
        for ((ms, expected) in listOf(7999L to false, 8000L to true, 3001L to true, 3000L to false,
            5000L to false, 8000L to true)) {
            running = allowNext(running, true, ms, false)
            assertEquals(expected, running)
        }
        assertTrue(allowNext(false, true, 1000, true))
        assertFalse(allowNext(true, false, 9000, true))
    }

    @Test fun mobileRequiresActualVideoAndRearmsOnlyAfterLeavingCellular() {
        val m = MobileNotice()
        assertNull(m.update(Route.MOBILE, false, true))
        assertNull(m.update(Route.LTE, true, false))
        assertEquals("正在使用移动网络，继续播放", m.update(Route.MOBILE, true, true))
        assertNull(m.update(Route.NR, true, true))
        assertNull(m.update(Route.OTHER, true, true))
        assertEquals("正在使用 4G 网络，继续播放", m.update(Route.LTE, true, true))
        assertNull(m.update(Route.NONE, false, true))
        assertEquals("正在使用 5G 网络，继续播放", m.update(Route.NR, true, true))
    }
}
