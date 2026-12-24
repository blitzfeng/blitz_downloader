package com.blitzfeng.blitzwatch

import com.blitzfeng.blitzwatch.data.Appearance
import com.blitzfeng.blitzwatch.data.LayoutMode
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.ui.DisplayMode
import com.blitzfeng.blitzwatch.ui.resolve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayModeTest {
    @Test
    fun shortSideBoundaryIsIndependentOfOrientation() {
        val settings = WatchSettings()
        for (side in listOf(320, 360, 599, 600, 720)) {
            assertEquals(side >= 600, settings.resolve(side, 1024, false).car)
            assertEquals(side >= 600, settings.resolve(1024, side, false).car)
        }
    }

    @Test
    fun forcedLayoutWinsUntilAutomaticIsRestored() {
        val car = WatchSettings(layout = LayoutMode.CAR)
        assertTrue(car.resolve(320, 640, false).car)
        assertTrue(car.resolve(640, 320, false).car)
        assertFalse(car.copy(layout = LayoutMode.AUTO).resolve(640, 320, false).car)
        val phone = WatchSettings(layout = LayoutMode.PHONE)
        assertFalse(phone.resolve(720, 1100, true).car)
        assertTrue(phone.copy(layout = LayoutMode.AUTO).resolve(720, 1100, true).car)
    }

    @Test
    fun appearanceFollowsSystemOnlyWhenRequested() {
        for (systemDark in listOf(true, false)) {
            for (appearance in Appearance.entries) {
                val dark = if (appearance == Appearance.SYSTEM) systemDark else appearance == Appearance.DARK
                val settings = WatchSettings(appearance = appearance)
                assertEquals(DisplayMode(false, dark), settings.resolve(360, 800, systemDark))
                assertEquals(DisplayMode(true, dark), settings.resolve(1024, 600, systemDark))
            }
        }
    }
}
