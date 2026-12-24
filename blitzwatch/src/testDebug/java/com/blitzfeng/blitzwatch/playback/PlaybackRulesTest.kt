package com.blitzfeng.blitzwatch.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRulesTest {
    @Test
    fun manualStepWrapsAtZeroAndPreservesPlayIntent() {
        for (play in listOf(true, false)) {
            assertEquals(SwitchTarget(2, 0, play), Step.PREVIOUS.target(0, 3, play))
            assertEquals(SwitchTarget(0, 0, play), Step.NEXT.target(2, 3, play))
            assertEquals(SwitchTarget(0, 0, play), Step.PREVIOUS.target(1, 3, play))
            assertNull(Step.NEXT.target(0, 0, play))
            assertNull(Step.NEXT.target(-1, 3, play))
        }
    }

    @Test
    fun acceptsEachPressCycleOnceRegardlessOfInterval() {
        val filter = PressFilter()
        assertTrue(filter.accept(1, Step.NEXT, 100, true, 0))
        assertFalse(filter.accept(1, Step.NEXT, 100, true, 0))
        assertFalse(filter.accept(1, Step.NEXT, 100, true, 1))
        assertFalse(filter.accept(1, Step.NEXT, 100, false, 0))
        assertTrue(filter.accept(1, Step.NEXT, 101, true, 0))
        assertTrue(filter.accept(1, Step.NEXT, 102, true, 0))
        assertTrue(filter.accept(1, Step.PREVIOUS, 102, true, 0))
    }

    @Test
    fun externalControlRequiresAllConditions() {
        assertTrue(canControl(true, true, true, 3, false))
        assertFalse(canControl(false, true, true, 3, false))
        assertFalse(canControl(true, false, true, 3, false))
        assertFalse(canControl(true, true, false, 3, false))
        assertFalse(canControl(true, true, true, 0, false))
        assertFalse(canControl(true, true, true, 3, true))
    }
}
