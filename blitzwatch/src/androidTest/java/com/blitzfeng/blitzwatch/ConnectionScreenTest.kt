package com.blitzfeng.blitzwatch

import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import com.blitzfeng.core.pairing.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.net.ServerSocket
import java.net.InetAddress
import java.io.DataOutputStream
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.room.Room
import com.blitzfeng.blitzwatch.data.library.MediaLibraryRepository
import com.blitzfeng.blitzwatch.data.library.WatchDatabase
import kotlinx.coroutines.runBlocking
import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.ui.*
import com.google.gson.JsonParser
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalTestApi::class)
internal class ConnectionScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val name = "p11-ui-test"
    private val secret = UUID.randomUUID().toString()
    private val catalogs = AtomicInteger()
    @Volatile private var single = false
    @Volatile private var empty = false
    @Volatile private var expired = false
    private var keepForRestart = false
    private val dbName = "p12-ui-test.db"
    private val db by lazy { Room.databaseBuilder(compose.activity, WatchDatabase::class.java, dbName).build() }
    private lateinit var library: MediaLibraryRepository

    @After fun clean() {
        db.close()
        if (keepForRestart) return
        compose.activity.deleteDatabase(dbName)
        File(compose.activity.noBackupFilesDir, name).delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("com.blitzfeng.blitzwatch.$name.v1") }
    }

    // 所有请求在进程内终止。重建编辑器和仓库后从 Keystore 恢复，不依赖测试对象的内存。
    private fun render(receiver: PairingCoordinator? = null) {
        val client = openListClient().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.encodedPath.removePrefix("/proxy/")
            val data = okio.Buffer().also { request.body?.writeTo(it) }.readUtf8()
            val path = if (url.startsWith("api/fs/")) JsonParser.parseString(data).asJsonObject.get("path").asString else ""
            val body = when (url) {
                "api/auth/login" -> """{"token":"$secret"}"""
                "api/me" -> """{"id":3,"disabled":false,"permission":0,"role":0}"""
                "api/fs/list" -> {
                    val rows = when (path) {
                        "/" -> if (empty) emptyList() else listOf("v1")
                        "/v1" -> if (single) listOf("second") else listOf("first", "second")
                        "/v1/first", "/v1/second" -> listOf("commits")
                        else -> listOf("1-v1.json")
                    }
                    val content = rows.joinToString { """{"name":"$it","is_dir":${!it.endsWith(".json")}}""" }
                    """{"total":${rows.size},"content":[$content]}"""
                }
                "api/fs/get" -> """{"is_dir":false,"raw_url":"d$path?sign=test"}"""
                else -> {
                    val id = url.split('/')[2]
                    val catalog = """{"schemaVersion":1,"libraryId":"$id","versionId":"v1","authors":[],"tags":[],"items":[]}"""
                    if (url.endsWith("catalog.json")) {
                        catalogs.incrementAndGet()
                        catalog
                    } else {
                        val sha = MessageDigest.getInstance("SHA-256").digest(catalog.toByteArray()).joinToString("") { "%02x".format(it) }
                        """{"schemaVersion":1,"libraryId":"$id","versionId":"v1","sequence":1,"parentVersionId":null,"completedAt":1700000000000,"catalog":{"path":"versions/v1/catalog.json","size":${catalog.length},"sha256":"$sha"}}"""
                    }
                }
            }
            val reply = when {
                expired && url == "api/me" -> """{"code":401}"""
                url.startsWith("api/") -> """{"code":200,"data":$body}"""
                else -> body
            }
            Response.Builder().request(request).code(200).protocol(Protocol.HTTP_1_1).message("OK")
                .body(reply.toResponseBody()).build()
        }.build()
        compose.runOnUiThread {
            val activity = compose.activity
            val repository = CloudConnectionRepository(KeystoreConnectionStore(activity, name), OpenListApi(client))
            library = MediaLibraryRepository(activity.lifecycleScope, { db }, repository::begin) { false }
            val editor = ConnectionEditor(activity.lifecycleScope, repository, library::activate)
            activity.setContent {
                WatchTheme(false) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        CompositionLocalProvider(LocalReceiver provides { receiver }) {
                            key(editor) {
                                WatchNavigation(
                                    WatchState(WatchSettings()), DisplayMode(false, false), {}, {}, false, {}, {}, {},
                                    Modifier.windowInsetsPadding(WindowInsets.systemBars).imePadding(), editor, library,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun waitFor(text: String) = compose.waitUntilExactlyOneExists(hasText(text, substring = true), 15000)
    private fun click(text: String) = compose.onNodeWithText(text).performScrollTo().assertIsDisplayed().performClick()
    private fun input(label: String, text: String) =
        compose.onNodeWithText(label).performScrollTo().performTextReplacement(text)

    @Test fun manualLoginSelectionSaveRestartExpiredSessionAndSwitch() {
        val restart = InstrumentationRegistry.getArguments().getString("p11Restart")
        render()
        if (restart == "read") {
            waitFor("已配置视频库 · second")
            waitFor("视频库为空 · 0 条视频")
            compose.onNodeWithText("已同步", substring = true).assertDoesNotExist()
            assertEquals(0, catalogs.get())
            return
        }
        waitFor("尚未配置媒体库")
        click("网盘配置")
        input("服务地址", "https://localhost:8044/proxy")
        input("普通账号", "reader")
        input("密码", secret)
        compose.onNodeWithText("密码").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        compose.onNodeWithText("保存配置").assertIsNotEnabled()
        empty = true
        click("测试连接")
        waitFor("BlitzDownloader")
        compose.onNodeWithText("保存配置").assertIsNotEnabled()
        empty = false
        click("测试连接")
        compose.waitUntilExactlyOneExists(hasText("选择视频库"), 15000)
        assertEquals(0, catalogs.get())
        compose.onNodeWithText("保存配置").assertIsNotEnabled()
        click("first")
        waitFor("视频库可读")
        assertNull(runBlocking { db.library().find("https://localhost:8044/proxy/", 3, "first") })
        compose.onNodeWithText("列表响应异常", substring = true).assertExists()
        click("保存配置")
        waitFor("配置已保存到本机")
        compose.waitUntil(10000) { library.state.value.count == 0 }
        assertEquals(1, catalogs.get())
        render()
        waitFor("已配置视频库 · first")
        waitFor("视频库为空 · 0 条视频")
        compose.onNodeWithText("已同步", substring = true).assertDoesNotExist()
        compose.onNode(hasText("设置") or hasContentDescription("设置")).performClick()
        waitFor("已配置视频库 · first")
        click("网盘配置")
        assertTrue(compose.onNodeWithText("密码").fetchSemanticsNode().config[SemanticsProperties.EditableText].isEmpty())
        expired = true
        click("已配置视频库 · first")
        waitFor("会话失效")
        compose.onNodeWithText("保存配置").assertIsNotEnabled()
        expired = false
        click("已配置视频库 · first")
        compose.waitUntilExactlyOneExists(hasText("选择视频库"), 15000)
        click("second")
        waitFor("视频库可读")
        click("保存配置")
        waitFor("待同步的列表编辑")
        click("取消")
        compose.onNodeWithText("已配置视频库 · first").assertExists()
        click("保存配置")
        click("确认切换")
        waitFor("配置已保存到本机")
        compose.waitUntil(10000) { library.state.value.scope?.libraryId == "second" && library.state.value.count == 0 }
        compose.onNodeWithContentDescription("返回").performScrollTo().performClick()
        waitFor("已配置视频库 · second")
        waitFor("视频库为空 · 0 条视频")
        compose.onNodeWithText("已配置视频库 · first", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("返回首页").performClick()
        render()
        waitFor("已配置视频库 · second")
        waitFor("视频库为空 · 0 条视频")
        assertEquals(2, catalogs.get())
        keepForRestart = restart == "write"
    }

    @Test fun navigateFromBothEntrancesAndKeepDraftOnlyDuringRecreation() {
        waitFor("尚未配置媒体库")
        click("网盘配置")
        input("普通账号", "reader")
        input("密码", secret)
        compose.activityRule.scenario.recreate()
        waitFor("普通账号")
        compose.onNodeWithText("reader").assertExists()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("尚未配置媒体库")
        compose.onNode(hasText("设置") or hasContentDescription("设置")).performClick()
        click("网盘配置")
        compose.onNodeWithText("reader").assertDoesNotExist()
        click("手机扫码配置")
        waitFor(LAN_ERROR)
        click("手动配置")
        compose.onNodeWithContentDescription("返回").performScrollTo().performClick()
        compose.onNodeWithText("布局模式").assertExists()
    }

    @Test fun bothThemesAndWindowsAllowScrollingToEveryFieldAndAction() {
        var size by mutableStateOf(DpSize(360.dp, 800.dp))
        var dark by mutableStateOf(false)
        compose.runOnUiThread {
            val editor = ConnectionEditor(compose.activity.lifecycleScope,
                CloudConnectionRepository(KeystoreConnectionStore(compose.activity, name)))
            compose.activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size) then
                    DeviceConfigurationOverride.FontScale(if (size.width == 320.dp) 1.6f else 1f)) {
                    WatchTheme(dark) {
                        ConnectionScreen(ConnectionState(Step.IDLE), editor, size.width != 360.dp) {}
                    }
                }
            }
        }
        for ((w,h) in listOf(360 to 800, 720 to 1100, 1024 to 600, 320 to 640)) {
            for (night in listOf(false, true)) {
                compose.runOnIdle { size = DpSize(w.dp, h.dp); dark = night }
                for (field in listOf("服务地址", "普通账号", "密码", "测试连接", "保存配置")) {
                    compose.onNodeWithText(field).performScrollTo().assertIsDisplayed()
                        .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                }
            }
        }
    }

    @Test fun twoProcessesPairOverLoopback() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("p81") == "true")
        LoopbackFixture.receiver().use { receiver ->
            render(receiver)
            waitFor("尚未配置媒体库")
            click("网盘配置")
            click("手机扫码配置")
            val display = runBlocking { withTimeout(8000) {
                receiver.state.first { it is PairState.Display || it is PairState.End } as PairState.Display
            } }
            // 仅模拟拍摄，把合成像素经本机回环交给另一个测试进程，不落盘。
            ServerSocket(48581, 1, InetAddress.getByName("127.0.0.1")).use { bridge ->
                bridge.soTimeout = 30000
                bridge.accept().use { socket ->
                    DataOutputStream(socket.getOutputStream().buffered()).use { out ->
                        LoopbackFixture.image(display).forEach(out::writeInt)
                    }
                }
            }
            waitFor("允许这台手机发送")
            click("允许这台手机发送")
            waitFor("登录验证")
            assertEquals(0, catalogs.get())
            click("核对无误，登录验证")
            waitFor("请选择手机指定")
            compose.onNodeWithText("first").assertIsNotEnabled()
            click("second")
            waitFor("保存配置")
            assertNull(KeystoreConnectionStore(compose.activity, name).read())
            click("保存配置")
            waitFor("配置已保存")
            assertEquals("second", KeystoreConnectionStore(compose.activity, name).read()?.scope?.libraryId)
            compose.waitUntil(10000) { library.state.value.count == 0 }
            assertEquals(1, catalogs.get())
        }
    }

    private fun pairedTarget(target: String, checkResult: (KeystoreConnectionStore) -> Unit) {
        val store = KeystoreConnectionStore(compose.activity, name)
        store.write(SavedConnection(Session(parseSite("https://example.invalid:8044/proxy"), 3, secret), "first"))
        single = true
        LoopbackFixture.receiver().use { receiver ->
            render(receiver)
            waitFor("已配置视频库 · first")
            click("网盘配置")
            click("手机扫码配置")
            val display = runBlocking { withTimeout(8000) {
                receiver.state.first { it is PairState.Display } as PairState.Display
            } }
            LoopbackFixture.sender(LoopbackFixture.image(display)).use { sender ->
                waitFor("允许这台手机发送")
                click("允许这台手机发送")
                runBlocking { withTimeout(8000) {
                    sender.state.first { it is PairState.Check && it.ready }
                } }
                waitFor("已允许，等待手机发送配置")
                compose.onNodeWithText("允许这台手机发送").assertDoesNotExist()
                val peer = sender.state.value as PairState.Check
                check(compose.onAllNodesWithText("${peer.device} · ${peer.code}").fetchSemanticsNodes().size == 1)
                sender.submit(com.blitzfeng.core.pairing.Candidate("https://example.invalid:8044/proxy/",
                    target, "reader", "fake-read"))
                waitFor("登录验证")
                click("核对无误，登录验证")
                checkResult(store)
            }
        }
        assertEquals("first", store.read()?.scope?.libraryId)
    }

    @Test fun cancelPairedSwitchPreservesEncryptedConnection() = pairedTarget("second") {
        waitFor("确认切换并保存")
        compose.onNodeWithText("待同步的列表编辑", substring = true).assertExists()
        click("拒绝或取消配对")
        waitFor("已配置视频库 · first")
    }

    @Test fun missingPairedTargetNeverSelectsOtherPublication() = pairedTarget("absent") {
        waitFor("找不到指定库")
        compose.onNodeWithText("确认切换并保存").assertDoesNotExist()
    }
}
