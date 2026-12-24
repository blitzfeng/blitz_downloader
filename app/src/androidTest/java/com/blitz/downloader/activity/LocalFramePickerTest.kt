package com.blitz.downloader.activity

import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitz.downloader.util.AiFrameImage
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class LocalFramePickerTest {
    @get:Rule val compose = createAndroidComposeRule<PreferenceLearningActivity>()

    @Test fun playPauseScrubAndConfirmExactFrame() {
        val fixture = File.createTempFile("picker", ".mp4", compose.activity.cacheDir)
        try {
            InstrumentationRegistry.getInstrumentation().context.assets.open("video-tap.mp4").use { input ->
                fixture.outputStream().use { input.copyTo(it) }
            }
            var selected: Pair<Long, ByteArray>? = null
            compose.runOnUiThread {
                compose.activity.setContent {
                    BlitzTheme {
                        LocalFramePicker("选择关键帧", "使用这张图", 300L, { Uri.fromFile(fixture) }, {}) { ms, bytes ->
                            selected = ms to bytes
                        }
                    }
                }
            }
            fun awaitImage() = compose.waitUntil(10000) {
                compose.onAllNodes(hasText("使用这张图") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            awaitImage()
            compose.onNodeWithText("播放").performScrollTo().performClick()
            compose.waitUntil(7000) {
                compose.onAllNodesWithContentDescription("所选画面").fetchSemanticsNodes().isEmpty() &&
                    compose.onAllNodesWithText("暂停").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("使用这张图").assertIsNotEnabled()
            compose.onNodeWithText("暂停").performClick()
            awaitImage()
            compose.onNodeWithContentDescription("拖动选择视频画面").performScrollTo().performTouchInput {
                swipe(centerLeft, center, 500)
            }
            awaitImage()
            compose.onNodeWithText("使用这张图").performClick()
            compose.runOnIdle {
                val result = requireNotNull(selected)
                assertTrue(result.first in 1200L..1800L)
                assertTrue(AiFrameImage.isFrame(result.second))
            }
        } finally {
            fixture.delete()
        }
    }
}
