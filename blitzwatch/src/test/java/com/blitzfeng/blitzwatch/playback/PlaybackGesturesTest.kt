package com.blitzfeng.blitzwatch.playback

import org.junit.Assert.*
import org.junit.Test

class PlaybackGesturesTest {
    @Test fun locksOnceAndRequiresDeliberateVerticalMotion() {
        val horizontal = DirectionLock(10f)
        assertNull(horizontal.update(6f, 8f))
        assertEquals(Axis.HORIZONTAL, horizontal.update(-9f, 8f))
        assertEquals(Axis.HORIZONTAL, horizontal.update(0f, -80f))
        assertNull(horizontal.step(-80f, 48f))
        val vertical = DirectionLock(10f)
        assertEquals(Axis.VERTICAL, vertical.update(7f, -9f))
        assertNull(vertical.step(-47f, 48f))
        assertEquals(Axis.VERTICAL, vertical.update(300f, 50f))
        assertEquals(false, vertical.step(50f, 48f))
        assertEquals(true, vertical.step(-50f, 48f))
    }

    @Test fun shortLongUnknownAndEdges() {
        assertNull(SeekRange(0, -1).target(.3f, false))
        assertNull(SeekRange(0, 0).target(.3f, true))
        val short = SeekRange(1200, 3000)
        assertEquals(0L, short.target(-.8f, false))
        assertEquals(1500L, short.target(.1f, false))
        assertEquals(2999L, short.target(1f, true))
        val long = SeekRange(500000, 3600000)
        assertEquals(501200L, long.target(.01f, false))
        assertEquals(380000L, long.target(-1f, false))
        assertEquals(1800000L, long.target(.5f, true))
    }

    @Test fun fillScalesFittedVideoUniformly() {
        assertEquals(1f, videoScale(3f, .5f, false))
        assertEquals(6f, videoScale(3f, .5f, true))
        assertEquals(4f, videoScale(.5f, 2f, true))
        assertEquals(1f, videoScale(.5f, .5f, true))
    }
}
