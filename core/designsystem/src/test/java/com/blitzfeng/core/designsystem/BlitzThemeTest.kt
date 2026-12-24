package com.blitzfeng.core.designsystem

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class BlitzThemeTest {
    @Test
    fun fixedLightColorsMatchXmlAndDialogs() {
        with(BlitzLightColorScheme) {
            assertEquals(Color(0xFF667EEA), primary)
            assertEquals(Color(0xFFF7F9FE), background)
            assertEquals(Color.White, surface)
            assertEquals(Color(0xFF333333), onSurface)
            assertEquals(Color(0xFF666666), onSurfaceVariant)
            assertEquals(Color(0xFFF1F3FC), surfaceContainerHigh)
        }
    }
}
