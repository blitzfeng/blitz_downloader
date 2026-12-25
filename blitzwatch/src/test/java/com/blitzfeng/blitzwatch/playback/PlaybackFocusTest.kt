package com.blitzfeng.blitzwatch.playback

import android.media.AudioManager.*
import org.junit.Assert.*
import org.junit.Test

class PlaybackFocusTest {
    private var playing = true
    private var granted = true
    private var abandoned = 0
    private val signals = mutableListOf<(Int) -> Unit>()
    private var callbacks = 0
    private val focus = PlaybackFocus({ listener ->
        signals.add(listener)
        if (granted) ({ abandoned++ }) else null
    }, { playing }, { callbacks++ })

    @Test fun transientAndDuckRequireOriginalRequest() {
        assertTrue(focus.acquire())
        val signal = signals.single()
        signal(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(focus.duck && focus.controls)
        signal(AUDIOFOCUS_GAIN)
        assertFalse(focus.duck)
        signal(AUDIOFOCUS_LOSS_TRANSIENT)
        playing = false
        signal(AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue(focus.waiting)
        assertFalse(focus.acquire())
        signal(AUDIOFOCUS_GAIN)
        assertTrue(focus.controls && focus.acquire())
        assertEquals(1, signals.size)
    }

    @Test fun manualPauseOrSwitchDuringLossCancelsRecovery() {
        focus.acquire()
        val old = signals.single()
        old(AUDIOFOCUS_LOSS_TRANSIENT)
        focus.reset()
        old(AUDIOFOCUS_GAIN)
        assertEquals(1, callbacks)
        assertFalse(focus.controls)
        assertTrue(focus.acquire())
        old(AUDIOFOCUS_LOSS)
        assertTrue(focus.controls)
        assertEquals(1, abandoned)
    }

    @Test fun permanentLossDeniedRequestAndBufferingCannotResume() {
        focus.acquire()
        signals.single()(AUDIOFOCUS_LOSS)
        signals.single()(AUDIOFOCUS_GAIN)
        assertFalse(focus.controls)
        granted = false
        assertFalse(focus.acquire())
        signals.last()(AUDIOFOCUS_GAIN)
        assertTrue(focus.blocked)
        granted = true
        playing = false
        assertTrue(focus.acquire())
        signals.last()(AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue(focus.blocked)
        assertFalse(focus.waiting)
    }

    @Test fun foregroundPreferenceAndPauseInvalidatePendingCallbacks() {
        focus.acquire()
        assertFalse(focus.leave(false))
        focus.acquire()
        assertTrue(focus.leave(true))
        focus.acquire()
        playing = false
        assertFalse(focus.leave(true))
        signals.forEach { it(AUDIOFOCUS_GAIN) }
        assertEquals(0, callbacks)
        assertEquals(3, abandoned)
        assertTrue(focus.controls)
    }
}
