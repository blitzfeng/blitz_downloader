package com.blitz.downloader.cloud

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitzfeng.core.pairing.PairState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.blitzfeng.core.pairing.LoopbackFixture
import com.blitzfeng.core.pairing.Candidate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.*
import java.io.File

@OptIn(ExperimentalTestApi::class)
class PairingScreenTest {
    @get:Rule val compose = createAndroidComposeRule<CloudActivity>()

    @Test fun entranceAndReturn() {
        if (BackupPolicy.selected(compose.activity) == BackupTarget.HOME)
            compose.onNodeWithText("查看 VPS 配置").performScrollTo().performClick()
        compose.onNodeWithText("配置东看看设备").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("扫描设备二维码"), 5000)
        compose.onNodeWithText("取消并返回").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("网盘备份与恢复"), 5000)
    }

    @Test fun syntheticFormKeyboardAndMask() {
        var size by mutableStateOf(DpSize(360.dp, 800.dp))
        var night by mutableStateOf(false)
        val peer = PairState.Check("演示设备（已失效）", "000000", true)
        val source = PairingSource("https://example.invalid/proxy/", "demo", "fixture")
        compose.runOnUiThread {
            compose.activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size) then
                    DeviceConfigurationOverride.FontScale(if (size.width == 320.dp) 1.6f else 1f) then
                    DeviceConfigurationOverride.DarkMode(night)) {
                    BlitzTheme {
                        Surface(Modifier.fillMaxSize()) {
                            Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                SendFields(peer, source) { _, _, _ -> error("不可发送") }
                            }
                        }
                    }
                }
            }
        }
        for ((w,h) in listOf(360 to 800, 800 to 360, 320 to 640)) for (dark in listOf(false, true)) {
            compose.runOnIdle { size = DpSize(w.dp, h.dp); night = dark }
            compose.onNodeWithText("设备密码").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            compose.onNodeWithText("已核对，发送配置").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithText("请核对", substring = true).performScrollTo()
            val image = compose.onRoot().captureToImage().asAndroidBitmap()
            File(compose.activity.cacheDir, "p81-send-$w-$dark.png").outputStream().use {
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        compose.onNodeWithText("设备密码").performScrollTo().performClick().performTextInput("fixture")
        compose.onNodeWithText("已核对，发送配置").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
    }

    @Test fun permissionBeforeResumeDenialAndLateResults() {
        compose.runOnUiThread {
            val owner = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this)
            }
            val registry = owner.lifecycle
            val results = mutableListOf<Boolean>()
            val gate = CameraPermission(registry) { results.add(it) }
            registry.currentState = Lifecycle.State.RESUMED
            Assert.assertTrue(gate.begin())
            Assert.assertFalse(gate.begin())
            registry.currentState = Lifecycle.State.STARTED
            gate.returned(true)
            gate.returned(false)
            Assert.assertTrue(results.isEmpty())
            registry.currentState = Lifecycle.State.RESUMED
            Assert.assertFalse(gate.requesting)
            gate.returned(true)
            Assert.assertEquals(listOf(true), results)
            Assert.assertTrue(gate.begin())
            gate.returned(false)
            Assert.assertEquals(listOf(true, false), results)
            for (arrived in listOf(true, false)) {
                Assert.assertTrue(gate.begin())
                registry.currentState = Lifecycle.State.STARTED
                if (arrived) gate.returned(true)
                registry.currentState = Lifecycle.State.CREATED
                registry.currentState = Lifecycle.State.RESUMED
                gate.returned(true)
                Assert.assertFalse(gate.requesting)
            }
            Assert.assertTrue(gate.begin())
            registry.currentState = Lifecycle.State.DESTROYED
            gate.returned(true)
            Assert.assertEquals(listOf(true, false), results)
        }
    }

    @Test fun oversizedFormClearsPasswordAndCanCorrectInSameSession() {
        val source = PairingSource("https://example.invalid/", "demo", "fixture")
        LoopbackFixture.receiver().use { receiver ->
            val display = runBlocking { withTimeout(8000) {
                receiver.state.first { it is PairState.Display } as PairState.Display
            } }
            LoopbackFixture.sender(LoopbackFixture.image(display)).use { sender ->
                val peer = runBlocking { withTimeout(8000) {
                    receiver.state.first { it is PairState.Check }
                    receiver.allow()
                    sender.state.first { it is PairState.Check && it.ready } as PairState.Check
                } }
                compose.runOnUiThread {
                    compose.activity.setContent {
                        BlitzTheme {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                SendFields(peer, source) { site, user, password ->
                                    sender.submit(Candidate(site, source.library, user, password))
                                }
                            }
                        }
                    }
                }
                val password = compose.onNodeWithText("设备密码")
                val send = compose.onNodeWithText("已核对，发送配置")
                compose.onNodeWithText("设备独立只读账号").performTextReplacement("reader")
                password.performTextReplacement("<".repeat(3000))
                send.performScrollTo().performClick()
                compose.waitUntilExactlyOneExists(hasText("尚未发送", substring = true), 5000)
                send.assertIsNotEnabled()
                check(password.fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
                check(sender.state.value === peer && receiver.state.value is PairState.Receiving)
                password.performTextReplacement("fixture")
                send.performScrollTo().assertIsEnabled().performClick()
                runBlocking { withTimeout(5000) { receiver.state.first { it is PairState.Review } } }
                check(receiver.verify()?.password == "fixture")
            }
        }
    }
}
