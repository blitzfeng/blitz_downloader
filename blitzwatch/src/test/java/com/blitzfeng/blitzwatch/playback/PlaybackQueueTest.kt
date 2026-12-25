package com.blitzfeng.blitzwatch.playback

import com.blitzfeng.blitzwatch.data.PlayCount
import org.junit.Assert.*
import org.junit.Test

class PlaybackQueueTest {
    private val queue = PlaybackQueue.start(listOf("01", "02", "03"), "02")!!

    @Test fun defaultStartsAtChosenItemAndStopsOnce() {
        val seen = mutableListOf<String>()
        repeat(6) {
            val turn = queue.turn
            seen += turn.id
            assertTrue(queue.complete(turn, PlayCount()))
            assertFalse(queue.complete(turn, PlayCount()))
        }
        assertEquals(listOf("02","02","02","03","03","03"), seen)
        assertTrue(queue.ended)
        assertFalse(queue.move(true))
        queue.play()
        assertFalse(queue.ended)
        assertEquals(1L, queue.turn.pass)
        assertEquals("03", queue.turn.id)
    }

    @Test fun changesApplyAtNaturalEnd() {
        repeat(2) { queue.complete(queue.turn, PlayCount(5)) }
        assertEquals(3L, queue.turn.pass)
        queue.complete(queue.turn, PlayCount(1))
        assertEquals("03", queue.turn.id)
        repeat(4) { queue.complete(queue.turn, PlayCount(5)) }
        assertEquals(5L, queue.turn.pass)
        assertFalse(queue.ended)
        queue.complete(queue.turn, PlayCount(5))
        assertTrue(queue.ended)
    }

    @Test fun infiniteAndManualChangesDiscardOldEvents() {
        repeat(105) { queue.complete(queue.turn, PlayCount.unlimited) }
        val old = queue.turn
        assertEquals("02", old.id)
        queue.pause()
        assertFalse(queue.complete(old, PlayCount(1)))
        assertTrue(queue.move(false))
        assertFalse(queue.move(false))
        assertFalse(queue.wantsPlay)
        assertEquals(1L, queue.turn.pass)
        queue.play()
        assertTrue(queue.move(true))
        assertFalse(queue.complete(old, PlayCount(1)))
        assertFalse(queue.complete(Turn(1, "02", 1), PlayCount(1)))
        assertEquals("02", queue.turn.id)
    }

    @Test fun exactStringIdsAndSnapshotBeyondLoadedWindows() {
        val ids = (0..500).map { "0$it" }.toMutableList()
        assertNull(PlaybackQueue.start(ids, "1"))
        val q = PlaybackQueue.start(ids, "01")!!
        ids.clear()
        repeat(499) { assertTrue(q.move(true)) }
        assertEquals("0500", q.turn.id)
        assertFalse(q.next)
    }

    @Test fun strictCustomInput() {
        for (value in listOf("", " ", "0", "00", "100", "1.5", "-1", "+2", "1 ")) {
            assertNull(PlayCount.custom(value))
        }
        for (n in 1..99) assertEquals(PlayCount(n), PlayCount.custom(n.toString()))
    }
}
