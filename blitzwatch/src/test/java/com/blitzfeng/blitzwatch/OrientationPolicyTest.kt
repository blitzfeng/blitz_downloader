package com.blitzfeng.blitzwatch

import com.blitzfeng.blitzwatch.car.OrientationPolicy
import com.blitzfeng.blitzwatch.car.prefersPortrait
import com.blitzfeng.blitzwatch.data.LayoutMode
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.ui.resolve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrientationPolicyTest {
    @Test
    fun deviceDefaultIsIndependentOfLayoutAndCanBeOverridden() {
        for (mode in LayoutMode.entries) {
            val settings = WatchSettings(layout = mode)
            assertFalse(settings.prefersPortrait(false, 599))
            assertTrue(settings.prefersPortrait(false, 600))
            assertTrue(settings.prefersPortrait(true, 320))
            assertTrue(settings.copy(startupPortrait = true).prefersPortrait(false, 320))
            assertFalse(settings.copy(startupPortrait = false).prefersPortrait(true, 720))
        }
    }

    @Test
    fun ignoredOrientationDoesNotRetryOrChangeActualWindow() {
        val requests = mutableListOf<Boolean>()
        val policy = OrientationPolicy()
        repeat(8) {
            policy.apply(true) { requests.add(it) }
            assertTrue(WatchSettings().resolve(1024, 600, false).car)
            assertFalse(WatchSettings().resolve(1024, 560, false).car)
        }
        repeat(3) { policy.apply(false) { requests.add(it) } }
        assertEquals(listOf(true, false), requests)
        val reopened = WatchSettings(startupPortrait = false)
        OrientationPolicy().apply(reopened.prefersPortrait(true, 720)) { assertFalse(it) }
    }
}
