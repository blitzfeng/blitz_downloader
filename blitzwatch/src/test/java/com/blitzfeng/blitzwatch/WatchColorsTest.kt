package com.blitzfeng.blitzwatch

import androidx.compose.ui.graphics.Color
import com.blitzfeng.blitzwatch.ui.WatchDark
import com.blitzfeng.blitzwatch.ui.WatchLight
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchColorsTest {
    @Test
    fun colorsMatchDayAndNightReference() {
        with(WatchLight) {
            assertEquals(Color(0xFFF6F8FC), background)
            assertEquals(Color.White, surface)
            assertEquals(Color(0xFF151B2E), onSurface)
            assertEquals(Color(0xFF535F77), onSurfaceVariant)
            assertEquals(Color(0xFF4056CE), secondary)
            assertEquals(Color(0xFFE0E7FF), secondaryContainer)
            assertEquals(Color(0xFF495EE8), primary)
        }
        with(WatchDark) {
            assertEquals(Color(0xFF10131B), background)
            assertEquals(Color(0xFF1B2130), surface)
            assertEquals(Color(0xFFF0F3FF), onSurface)
            assertEquals(Color(0xFFABB6CC), onSurfaceVariant)
            assertEquals(Color(0xFFB5C4FF), secondary)
            assertEquals(Color(0xFF303F74), secondaryContainer)
            assertEquals(Color(0xFFAFBEFD), primary)
        }
    }
}
