package com.blitzfeng.blitzwatch

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.ui.*
import com.blitzfeng.core.pairing.*
import org.junit.*
import java.io.File

@OptIn(ExperimentalTestApi::class)
internal class PairingScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun offlineRefreshManualAndBack() {
        var starts = 0
        var backs = 0
        compose.runOnUiThread {
            val editor = ConnectionEditor(compose.activity.lifecycleScope,
                CloudConnectionRepository(KeystoreConnectionStore(compose.activity, "p81-empty")))
            compose.activity.setContent {
                WatchTheme(false) {
                    CompositionLocalProvider(LocalReceiver provides { starts++; null }) {
                        ConnectionScreen(ConnectionState(Step.IDLE), editor, true) { backs++ }
                    }
                }
            }
        }
        fun click(label: String) = compose.onNodeWithText(label).performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("个人账号").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("设备配对二维码").assertDoesNotExist()
        compose.runOnIdle { Assert.assertEquals(0, starts) }
        click("手机扫码配置")
        compose.onNodeWithText(LAN_ERROR).assertExists()
        click("刷新二维码")
        click("手动配置")
        compose.onNodeWithText("服务地址").performScrollTo().assertIsDisplayed()
        click("手机扫码配置")
        click("拒绝或取消配对")
        compose.runOnIdle {
            Assert.assertEquals(3, starts)
            Assert.assertEquals(1, backs)
        }
    }

    @Test fun inactiveQrAcrossSizes() {
        var size by mutableStateOf(DpSize(360.dp, 800.dp))
        var night by mutableStateOf(false)
        val inactive = LoopbackFixture.inactive()
        Assert.assertNull(Invitation.parse(PairingQr.scan(PairingQr.pixels(inactive.qr))!!))
        compose.runOnUiThread {
            compose.activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size) then
                    DeviceConfigurationOverride.FontScale(if (size.width == 320.dp) 1.6f else 1f)) {
                    WatchTheme(night) {
                        Surface(Modifier.fillMaxSize()) {
                            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("手机扫码配置", style = MaterialTheme.typography.titleLarge)
                                QrPanel(inactive)
                            }
                        }
                    }
                }
            }
        }
        for ((w,h) in listOf(360 to 800, 1024 to 600, 320 to 640)) for (dark in listOf(false, true)) {
            compose.runOnIdle { size = DpSize(w.dp, h.dp); night = dark }
            val bounds = compose.onNodeWithContentDescription("设备配对二维码")
                .performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            Assert.assertEquals(bounds.right - bounds.left, bounds.bottom - bounds.top)
            val image = compose.onRoot().captureToImage().asAndroidBitmap()
            File(compose.activity.cacheDir, "p81-watch-$w-$dark.png").outputStream().use {
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
    }

    @Test fun refreshAndPauseInvalidateTheDisplayedSession() {
        val sessions = mutableListOf<PairingCoordinator>()
        compose.runOnUiThread {
            val editor = ConnectionEditor(compose.activity.lifecycleScope,
                CloudConnectionRepository(KeystoreConnectionStore(compose.activity, "p81-empty")))
            compose.activity.setContent {
                WatchTheme(false) {
                    CompositionLocalProvider(LocalReceiver provides { LoopbackFixture.receiver().also(sessions::add) }) {
                        ConnectionScreen(ConnectionState(Step.IDLE), editor, true) {}
                    }
                }
            }
        }
        compose.runOnIdle { Assert.assertTrue(sessions.isEmpty()) }
        compose.onNodeWithText("手机扫码配置").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("设备配对二维码"), 8000)
        compose.onNodeWithText("刷新二维码").performScrollTo().performClick()
        compose.waitUntil(8000) { sessions.size == 2 && sessions.last().state.value is PairState.Display }
        Assert.assertTrue(sessions.first().state.value is PairState.End)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
        Assert.assertTrue(sessions.last().state.value is PairState.End)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        compose.onNodeWithText(Outcome.REJECTED.hint).assertExists()
        Assert.assertEquals(2, sessions.size)
    }
}
