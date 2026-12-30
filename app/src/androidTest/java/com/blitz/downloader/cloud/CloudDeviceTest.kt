package com.blitz.downloader.cloud

import android.app.Notification
import android.app.NotificationManager
import android.database.sqlite.SQLiteDatabase
import android.media.MediaMetadataRetriever
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.view.drawToBitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.activity.MainActivity
import com.blitz.downloader.util.MediaPermissions
import com.blitz.downloader.data.*
import com.blitz.downloader.data.db.*
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import java.io.File

// 旧网盘用例明确选择 VPS，避免依赖设备上一次保存的策略。
internal class BackupSelectionRule(private val selection: BackupTarget? = BackupTarget.VPS) : org.junit.rules.ExternalResource() {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs get() = context.getSharedPreferences("cloud_backup_policy", 0)
    private var previous: String? = null

    override fun before() {
        check(context.packageName.endsWith(".recoveryvalidation"))
        previous = prefs.getString("selectedTarget", null)
        if (selection == null) prefs.edit().clear().commit() else BackupPolicy.select(context, selection)
    }

    override fun after() {
        prefs.edit().putString("selectedTarget", previous).commit()
    }
}

class BackupPolicyDeviceTest {
    @get:Rule(order = 0) val selection: org.junit.rules.TestRule = BackupSelectionRule(null)
    @get:Rule(order = 1) val compose = createAndroidComposeRule<CloudActivity>()

    @Test fun defaultHomeAndExplicitSelectionSurviveRecreationAndNotifications() {
        val app = compose.activity.application as RecoveryValidationApp
        compose.onNodeWithText("备份策略").assertDoesNotExist()
        compose.onNodeWithText("备份设置").performClick()
        val home = compose.onNodeWithText("家庭 NAS")
        val vps = compose.onNodeWithText("VPS")
        home.assertIsSelected()
        vps.assertIsNotSelected()
        compose.onNodeWithText("查看 VPS 配置").performScrollTo().performClick()
        compose.onNodeWithText("配置东看看设备").assertExists()
        home.assertIsSelected()
        vps.performScrollTo().performClick()
        compose.activityRule.scenario.recreate()
        vps.assertIsSelected()
        assertEquals(BackupTarget.VPS, BackupPolicy.selected(app))
        compose.activityRule.scenario.onActivity {
            // 保留 ActivityScenario 的入口标识，确保重建后仍能跟踪同一页面。
            it.startActivity(android.content.Intent(it.intent)
                .setFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(BackupTarget.EXTRA, BackupTarget.HOME.name))
        }
        compose.waitUntil(10000) {
            compose.onAllNodesWithText("网盘备份与恢复").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("备份设置").performClick()
        compose.waitUntil(10000) {
            compose.onAllNodesWithText("家庭 NAS 配置").fetchSemanticsNodes().isNotEmpty()
        }
        vps.assertIsSelected()
        assertEquals(BackupTarget.VPS, BackupPolicy.selected(app))
        home.performScrollTo().performClick()
        compose.activityRule.scenario.recreate()
        home.assertIsSelected()
        assertEquals(BackupTarget.HOME, BackupPolicy.selected(app))
    }

    @Test fun unconfiguredHomeDoesNotFallBackOrTriggerVpsTags() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        val vps = CloudStore(app)
        val home = CloudStore(app, BackupTarget.HOME)
        CloudStore.transfer.lock()
        try {
            vps.save(Config(Account("https://example.invalid/dav/", "fixture", "synthetic"),
                "saved", Scope(false, false, false), null, true, false, false))
            val before = vps.prefs.all
            val site = BackupPolicy.selected(app)
            assertEquals(BackupTarget.HOME, site)
            assertEquals(QuickBackup.SETUP, CloudStore(app, site).shortcut())
            vps.onTagsChanged()
            home.onTagsChanged()
            assertEquals(before, vps.prefs.all)
            assertFalse(home.prefs.contains("request"))
            BackupPolicy.select(app, BackupTarget.VPS)
            vps.onTagsChanged()
            assertEquals((before["request"] as Long) + 1, vps.prefs.getLong("request", 0))
            assertFalse(home.prefs.contains("request"))
        } finally {
            vps.save(null)
            CloudStore.transfer.unlock()
        }
    }

    @Test fun personalGrantRequiresPreviewBeforeQuickBackup() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        val home = CloudStore(app, BackupTarget.HOME)
        val site = "https://home.example.invalid:5246/"
        val login = PersonalBackupState("a".repeat(64), ready = true, backup = true)
        CloudStore.transfer.lock()
        try {
            home.save(null)
            assertEquals(QuickBackup.PREPARE, home.backupChanges(site, login))
            assertFalse(home.prefs.contains("request"))
            home.save(Config(Account.personal(site, login.scope), "demo", Scope(false,false,false),
                null, false, true, false))
            val before = home.prefs.getLong("request", 0)
            home.prefs.edit().putLong("done", before).commit()
            assertEquals(QuickBackup.PREPARE, home.backupChanges(site, login.copy(scope = "b".repeat(64))))
            assertEquals(QuickBackup.AUTHORIZE, home.backupChanges(site, login.copy(backup = false)))
            assertEquals(before, home.prefs.getLong("request", 0))
            assertEquals(QuickBackup.QUEUED, home.backupChanges(site, login))
            assertEquals(before + 1, home.prefs.getLong("request", 0))
        } finally {
            home.save(null)
            CloudStore.transfer.unlock()
        }
    }

    @Test fun onlyConfirmedExistingHomeLibraryDefaultsToIncremental() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        val home = CloudStore(app, BackupTarget.HOME)
        val vps = CloudStore(app)
        val account = Account.personal("https://home.example.invalid:5246/", "a".repeat(64))
        val config = Config(account,"demo",Scope(false,false,false),null,false,true,false)
        CloudStore.transfer.lock()
        try {
            home.save(config)
            assertTrue(home.prefs.getBoolean("manual",false))
            home.save(config,"previous")
            assertEquals("previous", home.prefs.getString("head", null))
            assertFalse(home.prefs.getBoolean("manual",true))
            assertEquals(home.prefs.getLong("request",0),home.prefs.getLong("fileRequest",-1))
            home.save(config,"previous",reuseHomeMedia = false)
            assertTrue(home.prefs.getBoolean("manual",false))
            vps.save(Config(Account("https://example.invalid/dav/","fixture","synthetic"),
                "demo",config.scope,null,false,true,false),"previous")
            assertTrue(vps.prefs.getBoolean("manual",false))
        } finally {
            home.save(null)
            vps.save(null)
            CloudStore.transfer.unlock()
        }
    }

    @Test fun conditionsOnlyNeverStartBackupOrGrantNewGaps() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        val store = CloudStore(app, BackupTarget.HOME)
        val config = Config(Account.personal("https://home.example.invalid:5246/", "a".repeat(64)),
            "demo",Scope(false,false,false),null,false,true,false,approvedGaps = setOf("known"),skipMissing = true)
        CloudStore.transfer.lock()
        try {
            store.save(config,"previous")
            val before = store.prefs.getLong("request",0)
            assertThrows(Problem::class.java) { store.updateHomeConditions(config.generation,false,true,false) }
            store.prefs.edit().putLong("done",before).commit()
            assertTrue(store.config()!!.prefersSkipping)
            store.updateHomeConditions(config.generation,false,true,false)
            assertTrue(store.config()!!.approvedGaps.orEmpty().isEmpty())
            assertFalse(store.config()!!.prefersSkipping)
            store.updateHomeConditions(config.generation,false,true,true)
            val saved = store.config()!!
            assertTrue(saved.prefersSkipping)
            assertTrue(saved.approvedGaps.orEmpty().isEmpty())
            assertFalse(saved.wifi)
            assertTrue(saved.charging)
            assertEquals(config.scope,saved.scope)
            assertEquals(before,store.prefs.getLong("request",0))
            assertEquals("previous",store.prefs.getString("head",null))
            assertThrows(Problem::class.java) { store.updateHomeConditions("old",true,false,false) }
        } finally {
            store.save(null)
            CloudStore.transfer.unlock()
        }
    }

    @Test fun bothConfiguredOnlySelectedQueueChanges() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        val vps = CloudStore(app)
        val home = CloudStore(app, BackupTarget.HOME)
        val site = "https://media.example.org:5245/"
        CloudStore.transfer.lock()
        try {
            for (store in listOf(vps, home)) {
                val url = if (store === home) site + "dav/" else "https://example.invalid/dav/"
                store.save(Config(Account(url, "fixture", "synthetic"), "library",
                    Scope(false, false, false), null, false, false, false))
                store.prefs.edit().putLong("done", store.prefs.getLong("request", 0)).commit()
            }
            val vpsBefore = vps.prefs.all
            val next = home.prefs.getLong("request", 0) + 1
            assertEquals(QuickBackup.SETUP, home.shortcut())
            assertEquals(QuickBackup.QUEUED, CloudStore(app, BackupPolicy.selected(app)).backupChanges(site))
            assertEquals(next, home.prefs.getLong("request", 0))
            assertEquals(vpsBefore, vps.prefs.all)
            val homeBefore = home.prefs.all
            BackupPolicy.select(app, BackupTarget.VPS)
            assertEquals(QuickBackup.QUEUED, CloudStore(app, BackupPolicy.selected(app)).shortcut())
            assertEquals((vpsBefore["request"] as Long) + 1, vps.prefs.getLong("request", 0))
            assertEquals(homeBefore, home.prefs.all)
        } finally {
            home.save(null)
            vps.save(null)
            CloudStore.transfer.unlock()
        }
    }
}

class CloudPanelTest {
    @get:Rule(order = 0) val selection: org.junit.rules.TestRule = BackupSelectionRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<CloudActivity>()

    @Test fun homeSetupKeepsVpsFieldsAndBothQueuesSeparate() {
        val app = compose.activity.application as RecoveryValidationApp
        val stores = BackupTarget.entries.map { CloudStore(app, it) }
        val before = stores.map { it.prefs.all }
        fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))
        fun awaitEnabled(label: String) = compose.waitUntil(10000) {
            compose.onAllNodes(hasText(label) and isEnabled()).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText("备份设置").performClick()
        awaitEnabled("测试读写连接")
        field("普通账号").performScrollTo().performTextReplacement("vps-draft")
        compose.onNodeWithText("家庭 NAS").performScrollTo().performClick()
        awaitEnabled("保存连接")
        compose.onNodeWithText("测试读写连接").assertDoesNotExist()
        compose.onNodeWithText("vps-draft").assertDoesNotExist()
        field("HTTPS 站点根地址").performScrollTo().performTextReplacement("https://media.example.org:5245/")
        compose.onNodeWithText("保存连接").performScrollTo().performClick()
        awaitEnabled("只读测试家庭账号")
        compose.onNodeWithText("WebDAV 目录 · https://media.example.org:5245/dav/").assertExists()
        for (label in listOf("仅 Wi-Fi","仅充电","跳过缺件作品","备份范围")) {
            compose.onNodeWithText(label).assertExists()
        }
        field("家庭备份账号").performScrollTo().performTextReplacement("dedicated-draft")
        compose.onNodeWithText("全盘普通账号").performScrollTo().performClick()
        compose.onNodeWithText("dedicated-draft").assertDoesNotExist()
        compose.onNodeWithText("WebDAV 目录 · https://media.example.org:5245/dav/BlitzDownloader/").assertExists()
        field("家庭备份账号").performScrollTo().performTextReplacement("home-draft")
        compose.activityRule.scenario.recreate()
        awaitEnabled("只读测试家庭账号")
        compose.onNodeWithText("home-draft").assertDoesNotExist()
        compose.onNodeWithText("清除连接配置").performScrollTo().performClick()
        compose.onNodeWithText("确认清除").performScrollTo().performClick()
        compose.waitUntil(10000) {
            compose.onAllNodesWithText("家庭连接已清除").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("只读测试家庭账号").assertDoesNotExist()
        compose.onNodeWithText("VPS").performScrollTo().performClick()
        awaitEnabled("测试读写连接")
        assertEquals(before, stores.map { it.prefs.all })
    }
    @Test fun homeSettingsSaveConditionsAndReturnWithoutUploading() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        val store = CloudStore(app,BackupTarget.HOME)
        val site = "https://home.example.invalid:5245/"
        fun click(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
        fun await(label: String) = compose.waitUntil(10000) {
            compose.onAllNodes(hasText(label) and isEnabled()).fetchSemanticsNodes().size == 1
        }
        CloudStore.transfer.lock()
        try {
            store.save(Config(Account(site + "dav/","fixture","synthetic"),"demo",Scope(false,false,true),
                null,false,true,false,approvedGaps = setOf("known"),skipMissing = true),"previous")
            val request = store.prefs.getLong("request",0)
            store.prefs.edit().putLong("done",request).putString("state","备份完成").commit()
            compose.onNodeWithText("备份设置").performClick()
            click("家庭 NAS")
            await("保存连接")
            compose.onNode(hasSetTextAction() and hasText("HTTPS 站点根地址")).performScrollTo().performTextReplacement(site)
            click("保存连接")
            await("只读测试家庭账号")
            compose.onNodeWithText("跳过缺件作品").assertIsOn()
            compose.onNodeWithText("允许网页显示已有 AI 摘要").assertIsOn()
            click("跳过缺件作品")
            click("仅 Wi-Fi")
            click("仅充电")
            click("仅保存备份条件")
            await("立即备份")
            compose.onNodeWithText("完整性检查").assertIsDisplayed()
            compose.onNodeWithText("仅充电").assertDoesNotExist()
            assertEquals(request, store.prefs.getLong("request",0))
            assertTrue(store.config()!!.approvedGaps.orEmpty().isEmpty())
            compose.onNodeWithText("备份设置").performClick()
            await("只读测试家庭账号")
            compose.onNodeWithText("跳过缺件作品").assertIsOff()
            compose.onNodeWithText("仅 Wi-Fi").assertIsOff()
            compose.onNodeWithText("仅充电").assertIsOn()
            click("清除连接配置")
            click("确认清除")
            compose.waitUntil(10000) { compose.onAllNodesWithText("家庭连接已清除").fetchSemanticsNodes().isNotEmpty() }
        } finally {
            store.save(null)
            CloudStore.transfer.unlock()
        }
    }

    @Test fun singleBackupActionTracksQueue() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        val store = CloudStore(app)
        val account = Account("https://example.invalid/dav/","fixture","synthetic")
        fun awaitAction(label: String) {
            compose.waitUntil(10000) {
                compose.onAllNodes(hasText(label) and isEnabled()).fetchSemanticsNodes().size == 1
            }
            for (other in listOf("立即备份","暂停","继续备份","按已保存配置立即备份") - label)
                compose.onNodeWithText(other).assertDoesNotExist()
        }
        CloudStore.transfer.lock()
        try {
            app.cloudFixture = MemoryDav()
            store.save(Config(account,"buttons",Scope(false,false,false),null,false,false,false))
            compose.activityRule.scenario.recreate()
            awaitAction("暂停")
            compose.waitUntil(10000) {
                compose.onAllNodesWithText("暂时无法获取容量", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            val request = store.prefs.getLong("request",0)
            compose.onNodeWithText("暂停").performScrollTo().performClick()
            awaitAction("继续备份")
            compose.onNodeWithText("继续备份").performScrollTo().performClick()
            awaitAction("暂停")
            assertEquals(request,store.prefs.getLong("request",0))
            store.prefs.edit().putLong("done",request).putString("state","备份完成").commit()
            awaitAction("立即备份")
            compose.onNodeWithText("备份策略").assertDoesNotExist()
            compose.onNodeWithText("仅 Wi-Fi").assertDoesNotExist()
            val primary = compose.onNodeWithText("立即备份").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val audit = compose.onNodeWithText("完整性检查").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(kotlin.math.abs(primary.center.y - audit.center.y) < 4f)
            compose.onNodeWithText("备份设置").performClick()
            compose.onNodeWithText("立即备份").assertDoesNotExist()
            compose.onNodeWithText("返回").performClick()
            awaitAction("立即备份")
            assertEquals(request,store.prefs.getLong("request",0))
            compose.onNodeWithText("立即备份").performScrollTo().performClick()
            awaitAction("暂停")
            assertEquals(request+1,store.prefs.getLong("request",0))
        } finally {
            store.save(null)
            app.cloudFixture = null
            CloudStore.transfer.unlock()
        }
    }

    @Test fun disabledBeforeConfirmation() {
        compose.waitUntil(10000) { compose.onAllNodesWithText("云备份已关闭").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("备份设置").performClick()
        compose.onNodeWithText("确认并开始备份").assertDoesNotExist()
        compose.onNodeWithText("测试读写连接").performScrollTo().performClick()
        compose.waitForIdle()
        assertFalse(CloudStore(compose.activity.application as RecoveryValidationApp).prefs.contains("generation"))
    }
}

class CloudConnectionTest {
    @get:Rule(order = 0) val selection: org.junit.rules.TestRule = BackupSelectionRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<CloudActivity>()

    @Test fun successfulTestPersistsOnlyCredentialsAndRefillsAfterReopen() {
        val app = compose.activity.application as RecoveryValidationApp
        val store = CloudStore(app)
        val remote = MemoryDav()
        val address = "https://example.invalid/dav/"
        remote.storage = true
        val name = "connection-fixture"
        val password = "test-only-password"
        compose.onNodeWithText("备份设置").performClick()
        val probe = compose.onNodeWithText("测试读写连接")
        fun awaitText(text: String) = compose.waitUntil(10000) {
            compose.onAllNodesWithText(text,substring=true).fetchSemanticsNodes().isNotEmpty()
        }
        fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))
        app.cloudFixture = remote
        try {
            compose.waitUntil(10000) {
                compose.onAllNodes(hasText("测试读写连接") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            field("HTTPS WebDAV 地址").performScrollTo().performTextReplacement(address)
            field("普通账号").performScrollTo().performTextReplacement(name)
            field("密码").performScrollTo().performTextReplacement(password)
            probe.performScrollTo().performClick()
            awaitText("连接成功，已加密保存到本机")
            awaitText("40.00 GiB")
            compose.onNodeWithText("已用").assertExists()
            compose.onNodeWithText("11.00 GiB").assertExists()
            compose.onNodeWithText("29.00 GiB").assertExists()
            awaitText("28.50 GiB")
            remote.outage = true
            compose.onNodeWithText("刷新容量").performScrollTo().performClick()
            awaitText("暂时无法获取容量")
            compose.onNodeWithText("29.00 GiB").assertDoesNotExist()
            remote.outage = false
            assertEquals(setOf("/dav/blitz-probe-v1.txt"),remote.data.keys)
            assertNull(store.config())
            assertFalse(store.prefs.contains("generation"))
            assertFalse(store.prefs.contains("request"))
            val encrypted = File(store.root,"tested-account").readBytes().decodeToString()
            assertTrue(listOf(address,name,password).none { it in encrypted })
            compose.activityRule.scenario.recreate()
            awaitText("已回填上次保存的连接")
            awaitText("29.00 GiB")
            field("HTTPS WebDAV 地址").assertTextContains(address)
            field("普通账号").assertTextContains(name)
            compose.onNodeWithText("备份范围").assertDoesNotExist()
            val authorization = Credentials.basic(name,password,Charsets.UTF_8)
            app.cloudFixture = Interceptor { chain ->
                val request = chain.request()
                val probeOnly = request.method == "HEAD" && request.url.encodedPath == "/dav/.blitz-sha256-v1"
                check(request.header("Authorization") == if (probeOnly) null else authorization)
                remote.intercept(chain)
            }
            probe.performScrollTo().performClick()
            awaitText("连接成功，已加密保存到本机")
            field("普通账号").performScrollTo().performTextReplacement("changed")
            compose.onNodeWithText("网盘存储空间").assertDoesNotExist()
            probe.performScrollTo().performClick()
            awaitText("更改地址或账号后需重新输入密码")
            field("密码").performScrollTo().performTextReplacement("invalid")
            app.cloudFixture = Interceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(401)
                    .message("unauthorized").body("".toResponseBody()).build()
            }
            probe.performScrollTo().performClick()
            awaitText("账号或密码错误")
            assertEquals(password,CloudStore(app).testedAccount()!!.password)
            compose.onNodeWithText("清除已保存的连接").performScrollTo().performClick()
            awaitText("已清除本机授权")
            assertNull(store.testedAccount())
            assertNull(store.config())
            compose.activityRule.scenario.recreate()
            compose.onNodeWithText(name).assertDoesNotExist()
            compose.onNodeWithText("清除已保存的连接").assertDoesNotExist()
        } finally {
            app.cloudFixture = null
            store.save(null)
        }
    }
}

class CloudPreviewTest {
    @get:Rule(order = 0) val selection: org.junit.rules.TestRule = BackupSelectionRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<CloudActivity>()

    @Test fun localRecoveryIdAndPrivateScopesCanBePreviewedBeforeKeyConfirmation() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        val store = CloudStore(app)
        val remote = MemoryDav()
        val db = app.database
        val path = "Download/bDouyin/videos/recovered.mp4"
        val work = localFileId(path)
        val video = app.mediaRecovery.access.local(path)
        compose.onNodeWithText("备份设置").performClick()
        val preview = compose.onNodeWithText("预览文件与容量")
        fun awaitText(text: String) = compose.waitUntil(10000) {
            compose.onAllNodesWithText(text,substring=true).fetchSemanticsNodes().isNotEmpty()
        }
        fun fill(label: String, value: String) {
            compose.onNode(hasSetTextAction() and hasText(label)).performScrollTo().performTextReplacement(value)
        }
        app.cloudFixture = remote
        try {
            db.clearAllTables()
            video.parentFile!!.mkdirs()
            video.writeBytes(InstrumentationRegistry.getInstrumentation().context.assets
                .open("recovery-one-second.mp4").use { it.readBytes() })
            val row = db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId=work,downloadType="recovered",
                userName="合成",filePath=path,restoredFromFiles=true))
            val dao = db.mediaRecoveryDao()
            dao.insert(RecoverySession("session",1,1))
            dao.insert(RecoveryBatch("batch","operation","session",1,"[]","test",1))
            val input = com.blitz.downloader.model.RecoveryInputs(path,listOf(path))
            dao.insert(RecoveryRecord(work,row,"batch",1,json.toJson(input)))
            fill("HTTPS WebDAV 地址","https://example.invalid/dav/")
            fill("普通账号","preview")
            fill("密码","fixture-only")
            compose.onNodeWithText("测试读写连接").performScrollTo().performClick()
            awaitText("连接成功，已加密保存到本机")
            val database = "加密数据库（含全库历史）"
            val attachments = "AI 诊断附件（图片明文，文本加密）"
            for (toggle in listOf(null,database,attachments,database)) {
                if (toggle != null) compose.onNodeWithText(toggle).performScrollTo().performClick()
                compose.onNodeWithText("确认并开始备份").assertDoesNotExist()
                preview.performScrollTo().assertIsEnabled().performClick()
                awaitText("本机可备份 1 部作品")
                if (toggle != null) awaitText("尚未确认恢复密钥")
                compose.onNodeWithText("确认并开始备份").assertIsNotEnabled()
            }
            assertEquals(setOf("/dav/blitz-probe-v1.txt"),remote.data.keys)
            assertNull(store.config())
            assertFalse(store.prefs.contains("generation"))
        } finally {
            app.cloudFixture = null
            store.save(null)
            db.clearAllTables()
            video.delete()
        }
    }
}

private class MemoryDav : Interceptor {
    val data: MutableMap<String,ByteArray> = java.util.concurrent.ConcurrentHashMap()
    var hashes = false
    var storage = false
    var outage = false
    var mismatch = false
    var batchSize = 0
    var uploaded = 0L
    var media = 0L
    var mediaRead = 0L
    var strongTags = true
    val mediaRequests = java.util.Collections.synchronizedList(mutableListOf<String>())
    var fail = ""
    var beforeWrite: (() -> Unit)? = null
    var readOnly = false
    var changeAfterInventory = false
    private fun inventory(path: String): String {
        val children = data.keys.filter { it.startsWith("$path/") }
            .map { it.removePrefix("$path/").substringBefore('/') }.distinct()
        return children.joinToString("") { name ->
            val child = "$path/$name"
            val bytes = data[child]
            val kind = if (bytes == null) "<D:collection/>" else ""
            """<D:response><D:href>$child</D:href><D:propstat><D:prop>
                <D:resourcetype>$kind</D:resourcetype>
                <D:getlastmodified>Tue, 02 Jan 2024 12:30:00 GMT</D:getlastmodified>
                <D:getcontentlength>${bytes?.size ?: 0}</D:getcontentlength>
                </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"""
        }
    }
    override fun intercept(chain: Interceptor.Chain): Response {
        val r = chain.request()
        val path = r.url.encodedPath
        if (readOnly) check(r.method == "PROPFIND" || (r.method == "GET" && "/commits/" in path))
        if ("/media/" in path) mediaRequests += r.method + " " + path
        var status = 200
        var body = ByteArray(0)
        if (storage && path == "/dav/.blitz-sha256-v1") {
            if (r.method == "HEAD") status = 204
            else if (outage) status = 503
            else {
                check(r.method == "POST" && r.header("Authorization") != null)
                body = """{"totalBytes":42949672960,"usedBytes":11811160064,"freeBytes":31138512896,"availableBytes":30601641984}""".toByteArray()
            }
        } else if (hashes && path == "/dav/.blitz-sha256-v1") {
            if (r.method == "HEAD") status = 204
            else if (outage) status = 503
            else {
                check(r.method == "POST" && r.header("Authorization") != null)
                val buf = Buffer()
                r.body!!.writeTo(buf)
                val paths = json.fromJson(buf.readUtf8(),Array<String>::class.java)
                batchSize = maxOf(batchSize,paths.size)
                body = json.toJson(paths.map { name ->
                    val bytes = data["/dav/" + name]
                    val hash = if (bytes != null && mismatch && "/media/" in name) "0".repeat(64)
                        else bytes?.inputStream()?.transfer()?.sha256
                    mapOf("path" to name,"size" to (bytes?.size ?: -1),"sha256" to hash)
                }).toByteArray()
            }
        } else when (r.method) {
            "PUT" -> {
                if (fail.isNotEmpty() && path.contains(fail)) throw java.io.IOException("模拟断网")
                beforeWrite?.invoke()
                check(path !in data)
                val sink = Buffer()
                r.body!!.writeTo(sink)
                synchronized(this) {
                    check(data.putIfAbsent(path,sink.readByteArray()) == null)
                    uploaded += data.getValue(path).size
                    if ("/media/" in path) media += data.getValue(path).size
                }
                status = 201
            }
            "MKCOL" -> status = 201
            "HEAD","GET" -> if (path in data) body = data.getValue(path) else status = 404
            "PROPFIND" -> {
                val entries = if (path.trimEnd('/') == HomeBackupRoot.FULL_DISK.path.trimEnd('/')) {
                    """<D:response><D:href>$path</D:href><D:propstat><D:prop>
                        <D:resourcetype><D:collection/></D:resourcetype></D:prop>
                        <D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>""" + inventory(path.trimEnd('/'))
                } else if (r.body!!.contentLength() > 0) inventory(path)
                    else data.keys.filter { it.startsWith("$path/") }.joinToString("") { "<D:href>$it</D:href>" }
                if (changeAfterInventory && path.endsWith("/versions")) {
                    changeAfterInventory = false
                    data["$path/new/catalog.json"] = byteArrayOf(1)
                }
                body = ("<D:multistatus xmlns:D=\"DAV:\">" + entries + "</D:multistatus>").toByteArray()
                status = 207
            }
            else -> error("禁止改写历史")
        }
        var range: String? = null
        if (status == 200 && r.method == "GET" && r.header("Range") != null) {
            val (start,end) = r.header("Range")!!.removePrefix("bytes=").split("-").map { it.toInt() }
            range = "bytes $start-$end/${body.size}"
            body = body.copyOfRange(start,end+1)
            status = 206
        }
        if (r.method == "GET" && "/media/" in path) synchronized(this) { mediaRead += body.size }
        return Response.Builder().request(r).protocol(Protocol.HTTP_1_1).message("fixture").code(status)
            .apply {
                if (range != null) header("Content-Range",range)
                if (status == 204) header("Blitz-Checksum","1")
                if (status == 204 && storage) header("Blitz-Storage","1")
                if (status == 200) header("ETag",(if (strongTags) "" else "W/") + "\"" + body.contentHashCode() + "\"")
            }
            .header("Content-Length",body.size.toString()).body(body.toResponseBody()).build()
    }
}

class HomeSkipTest {
    @get:Rule(order = 0) val selection: org.junit.rules.TestRule = BackupSelectionRule(BackupTarget.HOME)
    @get:Rule(order = 1) val compose = createAndroidComposeRule<CloudActivity>()

    @Test fun newGapsAreReportedAndRepairedWithoutPreview() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        val store = CloudStore(app,BackupTarget.HOME)
        val remote = MemoryDav()
        val site = "https://home.example.invalid:5245/"
        val account = Account(HomeBackupRoot.FULL_DISK.address(site),"fixture","synthetic")
        val config = Config(account,"skip",Scope(false,false,false),null,false,false,false,skipMissing=true)
        val dao = app.database.downloadedVideoDao()
        val access = app.mediaRecovery.access
        val files = mutableListOf<File>()
        suspend fun insert(work: String): File {
            val path = "Download/bDouyin/videos/${id()}.mp4"
            val file = access.local(path)
            files += file
            file.parentFile!!.mkdirs()
            dao.insert(DownloadedVideoEntity(awemeId=work,userName="测试作者",desc="测试作品$work",
                downloadType="post",filePath=path))
            return file
        }
        fun awaitBackup() = compose.waitUntil(30000) {
            check(!store.prefs.getBoolean("paused",false)) { store.prefs.getString("state","").orEmpty() }
            store.prefs.getLong("done",-1) == store.prefs.getLong("request",0)
        }
        fun awaitText(text: String) = compose.waitUntil(10000) {
            compose.onAllNodesWithText(text,substring=true).fetchSemanticsNodes().isNotEmpty()
        }
        fun queue() {
            assertEquals(QuickBackup.QUEUED,store.backupChanges(site))
            awaitBackup()
        }
        try {
            store.save(null)
            app.database.clearAllTables()
            app.homeFixture = remote
            compose.onNodeWithText("备份设置").performClick()
            awaitText("保存连接")
            compose.onNode(hasSetTextAction() and hasText("HTTPS 站点根地址")).performScrollTo().performTextReplacement(site)
            compose.onNodeWithText("保存连接").performScrollTo().performClick()
            awaitText("只读测试家庭账号")
            val first = insert("first")
            store.save(config)
            awaitBackup()
            assertNull(store.prefs.getString("head",null))
            assertFalse(store.prefs.contains("success"))
            assertTrue(remote.data.isEmpty())
            assertEquals(1,store.lastReport(config)!!.works.size)
            insert("good").writeText("complete")
            val second = insert("second")
            queue()
            val head = store.prefs.getString("head",null)
            assertNotNull(head)
            val report = CloudStore(app,BackupTarget.HOME).lastReport(config)!!
            assertEquals(2,report.works.size)
            assertTrue(report.works.all { "原视频不存在" in it.description })
            assertTrue(report.works.any { "测试作品second" in it.name })
            assertFalse(store.prefs.all.toString().contains("测试作品"))
            assertTrue(store.root.listFiles()!!.filter { it.name.startsWith("skipped-") }
                .all { !it.readBytes().decodeToString().contains("测试作品") })
            compose.onNodeWithText("返回").performClick()
            awaitText("查看跳过的作品（2）")
            compose.onNodeWithText("查看跳过的作品（2）").performClick()
            awaitText("测试作品second")
            awaitText("视频 first · 原视频不存在")
            queue()
            assertEquals(head,store.prefs.getString("head",null))
            assertEquals(2,store.lastReport(config)!!.works.size)
            store.updateHomeConditions(config.generation,false,false,false)
            assertEquals(QuickBackup.QUEUED,store.backupChanges(site))
            compose.waitUntil(30000) { store.prefs.getBoolean("paused",false) }
            assertEquals(head,store.prefs.getString("head",null))
            assertEquals(2,store.lastReport(config)!!.works.size)
            store.updateHomeConditions(config.generation,false,false,true)
            first.writeText("first repaired")
            assertEquals(QuickBackup.RESUMED,store.backupChanges(site))
            awaitBackup()
            assertTrue(store.lastReport(config)!!.works.single().name.contains("second"))
            second.writeText("second repaired")
            queue()
            assertNull(store.lastReport(config))
            compose.waitUntil(5000) { compose.onAllNodesWithText("跳过的作品",substring=true).fetchSemanticsNodes().isEmpty() }
            val latest = Publication(WebDav(account,OkHttpClient.Builder().addInterceptor(remote),home=true),"skip")
                .history(latestOnly=true).latest!!
            assertEquals(setOf("good","first","second"),latest.catalog.items.map { it.id }.toSet())
            compose.onNodeWithText("备份设置").performClick()
            awaitText("清除连接配置")
            compose.onNodeWithText("清除连接配置").performScrollTo().performClick()
            compose.onNodeWithText("确认清除").performScrollTo().performClick()
            awaitText("家庭连接已清除")
        } finally {
            store.save(null)
            app.homeFixture = null
            files.forEach { it.delete() }
            app.database.clearAllTables()
        }
    }
}

class HomeVideoHistoryTest {
    @get:Rule(order = 0) val selection: org.junit.rules.TestRule = BackupSelectionRule(BackupTarget.HOME)
    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    @Test fun homePublicationAndReadOnlyBackfillRefreshSelectedBadges() = runBlocking<Unit> {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        val permissions = MediaPermissions.requiredPermissions().toMutableList()
        if (android.os.Build.VERSION.SDK_INT >= 33) permissions.add(android.Manifest.permission.POST_NOTIFICATIONS)
        permissions.forEach { instrument.uiAutomation.grantRuntimePermission(app.packageName, it) }
        val store = CloudStore(app, BackupTarget.HOME)
        val vps = CloudStore(app, BackupTarget.VPS)
        val previous = vps.prefs.all
        val remote = MemoryDav()
        val site = "https://home.example.invalid:5245/"
        val account = Account(HomeBackupRoot.FULL_DISK.address(site), "fixture", "synthetic")
        val config = Config(account, "history", Scope(false,false,false), null, false,false,false)
        val path = "Download/bDouyin/videos/" + id() + ".mp4"
        val file = app.mediaRecovery.access.local(path)
        val index = app.videoIndexFor(BackupTarget.HOME)
        fun awaitBadge(name: String) = compose.waitUntil(12000) {
            compose.onAllNodesWithContentDescription(name).fetchSemanticsNodes().size == 1
        }
        fun awaitBackup() = compose.waitUntil(30000) {
            check(!store.prefs.getBoolean("paused",false)) { store.prefs.getString("state","").orEmpty() }
            store.prefs.getLong("done",-1) == store.prefs.getLong("request",0)
        }
        try {
            app.homeFixture = remote
            store.save(null)
            app.database.clearAllTables()
            file.parentFile!!.mkdirs()
            file.writeText("fixture")
            val row = DownloadedVideoEntity(awemeId = id(), downloadType = "post",
                userName = "合成", filePath = path, createdAtMillis = 100L)
            app.database.downloadedVideoDao().insert(row)
            ActivityScenario.launch<MainActivity>(MainActivity.intentFor(app, MainActivity.TAB_MANAGE)).use {
                awaitBadge("仅本地")
                store.save(config)
                awaitBackup()
                awaitBadge("已备份")
                assertEquals(store.prefs.getString("head",null), checkNotNull(index.link(row)).version)
                assertNull(app.videoIndex.link(row))
                BackupPolicy.select(app, BackupTarget.VPS)
                awaitBadge("仅本地")
                BackupPolicy.select(app, BackupTarget.HOME)
                awaitBadge("已备份")

                // 模拟升级前仅保留家庭备份版本、还未在本机建立关联。
                val uploaded = remote.uploaded
                remote.mediaRequests.clear()
                index.commit(VideoScan("","",emptySet()), emptyList())
                assertEquals(VideoPlace.PENDING, app.videoIndex.place(row))
                app.checkVideoHistory()
                compose.waitUntil(15000) { app.videoIndex.place(row) == VideoPlace.BACKED }
                awaitBadge("已备份")
                assertEquals(uploaded, remote.uploaded)
                assertTrue(remote.mediaRequests.isEmpty())
                index.commit(VideoScan("","",emptySet()), emptyList())
                assertEquals(QuickBackup.QUEUED, store.backupChanges(site))
                awaitBackup()
                assertEquals(VideoPlace.BACKED, app.videoIndex.place(row))
                assertEquals(uploaded, remote.uploaded)
                assertEquals("fixture", file.readText())
                file.writeText("altered")
                index.history.check(force = true)
                awaitBadge("仅本地")
                assertEquals(previous, vps.prefs.all)
            }
        } finally {
            store.save(null)
            app.homeFixture = null
            app.database.clearAllTables()
            file.delete()
        }
    }
}

class CloudHistoryTest {
    @get:Rule(order = 0) val selection: org.junit.rules.TestRule = BackupSelectionRule()
    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    @Test fun existingCatalogBackfillsOnOpenAndOnlyOnce() = runBlocking<Unit> {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        MediaPermissions.requiredPermissions().forEach { instrument.uiAutomation.grantRuntimePermission(app.packageName,it) }
        val store = CloudStore(app)
        val db = app.database
        val remote = MemoryDav().apply { hashes = true }
        val catalogReads = java.util.concurrent.atomic.AtomicInteger()
        val offline = java.util.concurrent.atomic.AtomicBoolean(false)
        app.cloudFixture = Interceptor { chain ->
            if (chain.request().url.encodedPath.endsWith("/catalog.json")) {
                catalogReads.incrementAndGet()
                if (offline.get()) throw java.io.IOException("模拟断网")
            }
            remote.intercept(chain)
        }
        val folder = File(app.cacheDir,id()).apply { mkdirs() }
        val paths = (1..4).map { "Download/bDouyin/videos/" + id() + ".mp4" }
        val files = paths.map { app.mediaRecovery.access.local(it) }
        val index = app.videoIndex
        val config = Config(Account("https://example.invalid/dav/","fixture","synthetic"),"history",Scope(false,false,false),null,false,false,false)
        val dao = db.downloadedVideoDao()
        try {
            db.clearAllTables()
            val rows = paths.mapIndexed { n,path ->
                val row = DownloadedVideoEntity(awemeId = if (n == 0) "" else id(),downloadType = "post",
                    userName = "测试$n",filePath = path,createdAtMillis = 100L + n)
                files[n].parentFile!!.mkdirs()
                files[n].writeText("fixture-$n")
                row.copy(id = dao.insert(row))
            }
            // 模拟安装旧版时完成的发布，既没有本机视频关联，也没有文件指纹。
            val pub = Publication(app.cloudClient(config.account) {},config.library)
            val plan = CloudSnapshot(app).scan(folder,config.library,config.scope,null)
            val commit = pub.publish(plan,config.scope,null,pub.history(),folder)
            val original = rows[0]
            val altered = rows[1]
            val released = rows[2]
            val normal = rows[3]
            files[1].writeText("fixture-X")
            val link = VideoLink(released.videoKey,config.destination,commit.versionId,
                plan.catalog.items.single { it.id == released.videoKey }.members.single(),released.videoPath,"",true)
            index.save(link)
            check(files[2].delete())
            CloudStore.transfer.lock()
            try {
                store.save(config,commit.versionId)
                store.pause()
            } finally { CloudStore.transfer.unlock() }
            val uploaded = remote.uploaded
            remote.mediaRequests.clear()
            assertEquals(VideoPlace.PENDING,index.place(original))
            assertEquals(VideoPlace.CLOUD,index.place(released))
            BackupPolicy.select(app, BackupTarget.HOME)
            assertEquals(VideoPlace.CLOUD,index.place(released))
            assertEquals(VideoPlace.LOCAL,index.place(original))
            BackupPolicy.select(app, BackupTarget.VPS)
            offline.set(true)
            index.history.check()
            assertEquals(VideoPlace.PENDING,index.place(original))
            assertTrue(index.history.progress.value.message.contains("未完成"))
            offline.set(false)
            store.prefs.edit().putString("head","wrong").commit()
            index.history.check()
            assertEquals(VideoPlace.PENDING,index.place(original))
            assertNull(index.link(original))
            store.prefs.edit().putString("head",commit.versionId).commit()
            val before = catalogReads.get()
            ActivityScenario.launch<MainActivity>(MainActivity.intentFor(app, MainActivity.TAB_MANAGE)).use { screen ->
                compose.waitUntil(25000) {
                    index.place(normal) == VideoPlace.BACKED &&
                        compose.onAllNodesWithContentDescription("已备份").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithContentDescription("仅云端").assertIsDisplayed()
                compose.onNodeWithContentDescription("仅本地").assertIsDisplayed()
                assertEquals(VideoPlace.BACKED,index.place(original))
                assertEquals(VideoPlace.LOCAL,index.place(altered))
                assertEquals(link,index.link(released))
                assertEquals(before + 1,catalogReads.get())
                index.history.check()
                assertEquals(before + 1,catalogReads.get())
                // 强制重核需反映文件变化，通过局部绑定刷新图标，不依赖刷新整页。
                files[3].writeText("changed-size")
                index.history.check(force = true)
                assertEquals(VideoPlace.LOCAL,index.place(normal))
                compose.waitUntil(12000) {
                    compose.onAllNodesWithContentDescription("仅本地").fetchSemanticsNodes().size == 2
                }
                screen.onActivity { activity ->
                    val grid = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(com.blitz.downloader.R.id.rvManageVideos)
                    val card = grid.getChildAt(0)
                    val badge = card.findViewById<android.view.View>(com.blitz.downloader.R.id.videoPlaceBadge)
                    assertTrue(badge.isShown)
                    val parent = badge.parent as android.view.View
                    assertTrue(badge.left > parent.width / 2 && badge.top > parent.height / 2)
                    val size = kotlin.math.round(24 * badge.resources.displayMetrics.density).toInt()
                    assertEquals(size,badge.width)
                    assertEquals(size,badge.height)
                    // 验证整个 ComposeView 子树，避免应用主题在圆形角标外画出白色方角。
                    val pixels = badge.drawToBitmap()
                    for (x in listOf(0,size-1)) for (y in listOf(0,size-1)) {
                        assertEquals(0,android.graphics.Color.alpha(pixels.getPixel(x,y)))
                    }
                    assertTrue(android.graphics.Color.alpha(pixels.getPixel(size/2,size/2)) > 0)
                    pixels.recycle()
                }
                captureStorageBadges(screen,app)
            }
            assertEquals(uploaded,remote.uploaded)
            assertTrue(remote.mediaRequests.isEmpty())
            assertTrue(files[0].isFile)
            assertFalse(files[2].exists())
            assertEquals(4,dao.getAll().size)
            assertTrue(store.prefs.getBoolean("paused",false))
        } finally {
            store.save(null)
            app.cloudFixture = null
            files.forEach { it.delete() }
            folder.deleteRecursively()
            db.clearAllTables()
        }
    }

    // 可选的视觉回归样张。使用实际卡片和合成封面，按顺序展示全部存储状态。
    private fun captureStorageBadges(screen: ActivityScenario<MainActivity>, app: RecoveryValidationApp) {
        if (InstrumentationRegistry.getArguments().getString("captureStorageUi") != "true") return
        screen.onActivity { activity ->
            val grid = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(com.blitz.downloader.R.id.rvManageVideos)
            val colors = listOf(0xff539b9b,0xffc38471,0xff7080bf,0xffb79362)
            for ((i,place) in VideoPlace.values().withIndex()) {
                val card = grid.getChildAt(i)
                val holder = grid.getChildViewHolder(card) as com.blitz.downloader.adapter.ManageGridAdapter.ViewHolder
                val row = DownloadedVideoEntity(awemeId="preview$i",userName=place.label,downloadType="post",watched=true)
                holder.bind(com.blitz.downloader.model.ManageGridItem(row,place=place),false,false)
                val cover = card.findViewById<android.widget.ImageView>(com.blitz.downloader.R.id.ivCover)
                cover.setImageDrawable(android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                    intArrayOf(colors[i].toInt(),0xff28334a.toInt())))
                cover.scaleType = android.widget.ImageView.ScaleType.FIT_XY
            }
        }
        compose.waitForIdle()
        screen.onActivity { activity ->
            val grid = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(com.blitz.downloader.R.id.rvManageVideos)
            val image = grid.drawToBitmap()
            File(app.cacheDir,"storage-badges.png").outputStream().use {
                image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
            }
            image.recycle()
        }
    }
}

class CloudReleaseTest {
    @get:Rule(order = 0) val selection: org.junit.rules.TestRule = BackupSelectionRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<CloudActivity>()

    @Test fun releasedBlankVideoSurvivesCumulativeTagsAndNewFullBackup() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        val db = app.database
        val remote = MemoryDav().apply { hashes = true }
        app.cloudFixture = remote
        val store = CloudStore(app)
        val path = "Download/bDouyin/videos/" + id() + ".mp4"
        val cover = path.replace("/videos/","/covers/").replace(".mp4",".jpg")
        val access = app.mediaRecovery.access
        val video = access.local(path)
        val image = access.local(cover)
        val dir = File(app.cacheDir,id()).apply { mkdirs() }
        val key = RecoveryKey.generate()
        val config = Config(Account("https://example.invalid/dav/","fixture","synthetic"),"tags",
            Scope(true,false,false),key.export(),true,false,false)
        val pub = Publication(app.cloudClient(config.account) {},config.library)
        fun completed(): Version {
            compose.waitUntil(45000) {
                check(!store.prefs.getBoolean("paused",false)) { store.prefs.getString("state","").orEmpty() }
                store.action() == BackupAction.START
            }
            return pub.history().latest!!
        }
        val restore = CloudRestore(app,RecoveryMediaAccess(app,File(dir,"fresh")))
        suspend fun checkTags(version: Version, vararg expected: String) {
            val prepared = restore.prepare(pub,version,true,key)
            try {
                SQLiteDatabase.openDatabase(prepared.database!!.path,null,SQLiteDatabase.OPEN_READONLY).use { sql ->
                    assertEquals(expected.toList(),sql.rows("SELECT tagName FROM video_tags WHERE awemeId='' ORDER BY tagName") { getString(0) })
                    assertEquals("",sql.rows("SELECT awemeId FROM downloaded_videos") { getString(0) }.single())
                }
                assertEquals(2,prepared.placements.size)
            } finally { prepared.directory.deleteRecursively() }
        }
        try {
            store.save(null)
            db.clearAllTables()
            video.parentFile!!.mkdirs()
            val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("recovery-one-second.mp4").use { it.readBytes() }
            video.writeBytes(bytes)
            image.parentFile!!.mkdirs()
            image.outputStream().use {
                android.graphics.Bitmap.createBitmap(8,8,android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.JPEG,90,it)
            }
            val dao = db.downloadedVideoDao()
            val row = dao.insert(DownloadedVideoEntity(awemeId="",downloadType="recovered",userName="合成",
                restoredFromFiles=true,filePath=path,coverPath=cover))
            db.tagDao().insert(TagEntity("旧名",id=1))
            db.videoTagDao().insert(VideoTagEntity("","旧名"))
            store.save(config)
            val full = completed()
            val storage = VideoStorage(app)
            val ids = listOf(row)
            val release = storage.run(ids,false)
            assertEquals(release.skipped.toString(),1,release.ready.size)
            assertEquals(1,storage.run(ids,false,release.ready).ready.size)
            assertFalse(video.exists())
            val reads = remote.mediaRequests.toList()
            val uploaded = remote.uploaded
            suspend fun edit(vararg names: String): Version {
                db.videoTagDao().deleteAllForVideo("")
                names.forEach { db.videoTagDao().insert(VideoTagEntity("",it)) }
                store.onTagsChanged()
                return completed().also {
                    assertEquals(full.commit.fullBase(),it.commit.tagBase)
                    assertEquals(full.catalog.items.single().files(),it.catalog.items.single().files())
                }
            }
            db.tagDao().rename("旧名","改名")
            db.tagDao().insert(TagEntity("新增",id=2))
            val both = edit("改名","新增")
            db.tagDao().rename("改名","新名")
            db.tagDao().delete("新增")
            val one = edit("新名")
            val clear = edit()
            assertEquals(reads,remote.mediaRequests.toList())
            assertTrue(remote.uploaded-uploaded < full.commit.database!!.size)
            assertTrue(app.videoIndex.link(dao.getByRowId(row)!!)!!.released)
            assertTrue(access.readableCover(cover))
            checkTags(full,"旧名")
            checkTags(both,"改名","新增")
            // 所选增量直接依赖完整库，不依赖上一份增量密文。
            val middle = "/dav/" + pub.base + both.commit.database!!.path
            val earlier = remote.data.remove(middle)!!
            checkTags(one,"新名")
            checkTags(clear)
            remote.data[middle] = earlier
            val basePath = "/dav/" + pub.base + full.commit.database!!.path
            val original = remote.data.remove(basePath)!!
            assertTrue(runCatching { restore.prepare(pub,clear,true,key) }.isFailure)
            assertEquals(1,pub.checkIntegrity(clear.commit.versionId,false).missing)
            remote.data[basePath] = original
            CloudVideo.open(app,dao.getByRowId(row)!!.videoKey,true).use {
                val block = ByteArray(12)
                assertEquals(12,it.readAt(0,block,0,12))
                assertArrayEquals(bytes.copyOf(12),block)
            }
            store.backupDatabase()
            val fresh = completed()
            assertNull(fresh.commit.tagBase)
            assertTrue(fresh.commit.sequence > clear.commit.sequence)
            checkTags(fresh)
            val back = storage.run(ids,true)
            assertEquals(1,storage.run(ids,true,back.ready).ready.size)
            assertArrayEquals(bytes,video.readBytes())
        } finally {
            store.save(null)
            video.delete()
            image.delete()
            dir.deleteRecursively()
            app.cloudFixture = null
            db.clearAllTables()
        }
    }

    @Test fun blankLegacyRowsAndIdenticalContentAreIndependent() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        val db = app.database
        val remote = MemoryDav().apply { hashes = true }
        app.cloudFixture = remote
        val store = CloudStore(app)
        val path = "Download/bDouyin/videos/" + id() + ".mp4"
        val cover = path.replace("/videos/","/covers/").replace(".mp4",".jpg")
        val other = path.replace(".mp4","_other.mp4")
        val access = app.mediaRecovery.access
        val video = access.local(path)
        val image = access.local(cover)
        val duplicate = access.local(other)
        val directory = File(app.cacheDir,id()).apply { mkdirs() }
        try {
            db.clearAllTables()
            video.parentFile!!.mkdirs()
            video.writeBytes(InstrumentationRegistry.getInstrumentation().context.assets.open("recovery-one-second.mp4").use { it.readBytes() })
            video.copyTo(duplicate)
            image.parentFile!!.mkdirs()
            image.outputStream().use {
                android.graphics.Bitmap.createBitmap(8,8,android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.JPEG,90,it)
            }
            val dao = db.downloadedVideoDao()
            val first = dao.insert(DownloadedVideoEntity(awemeId="",downloadType="recovered",userName="合成",
                restoredFromFiles=true,filePath=path,coverPath=cover))
            val second = dao.insert(DownloadedVideoEntity(awemeId="independent",downloadType="like",userName="合成",
                filePath=other,coverPath=cover))
            val config = Config(Account("https://example.invalid/dav/","fixture","synthetic"),"other",Scope(false,false,false),null,false,true,false)
            val pub = Publication(app.cloudClient(config.account) {},config.library)
            val plan = CloudSnapshot(app,target=config.destination).scan(directory,config.library,config.scope,null)
            val published = pub.publish(plan,config.scope,null,pub.history(),directory)
            assertEquals(2,plan.catalog.items.size)
            assertEquals(2,plan.unique.size)
            assertTrue(dao.getByRowId(first)!!.videoKey.startsWith("local-row-"))
            CloudStore.transfer.lock()
            try {
                store.save(config,published.versionId)
                store.pause()
            } finally { CloudStore.transfer.unlock() }
            val actions = VideoStorage(app)
            val selected = listOf(first)
            val preview = actions.run(selected,false)
            assertEquals(preview.skipped.toString(),1,preview.ready.size)
            val shared = dao.insert(DownloadedVideoEntity(awemeId="shared",downloadType="like",userName="合成",
                filePath=path,coverPath=cover))
            assertTrue(actions.run(selected,false,preview.ready).ready.isEmpty())
            assertTrue(video.exists())
            dao.deleteByRowId(shared)
            check(image.delete())
            val repair = actions.run(selected,false)
            assertTrue(repair.ready.single().repair)
            val done = actions.run(selected,false,repair.ready)
            assertEquals(done.skipped.toString(),1,done.ready.size)
            assertTrue(access.readableCover(cover))
            assertFalse(video.exists())
            assertTrue(duplicate.exists())
            assertNull(app.videoIndex.link(dao.getByRowId(second)!!))
            assertEquals("",dao.getByRowId(first)!!.awemeId)
            store.save(null)
            assertTrue(runCatching { CloudVideo.open(app,dao.getByRowId(first)!!.videoKey,true) }.isFailure)
            assertTrue(app.videoIndex.link(dao.getByRowId(first)!!)!!.released)
        } finally {
            store.save(null)
            video.delete()
            image.delete()
            duplicate.delete()
            directory.deleteRecursively()
            app.cloudFixture = null
            db.clearAllTables()
        }
    }

    @Test fun recoveredSelectionRetainsMetadataAndRoundTrips() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        val db = app.database
        val remote = MemoryDav().apply { hashes = true }
        app.cloudFixture = remote
        val path = "Download/bDouyin/videos/" + id() + ".mp4"
        val work = localFileId(path)
        val cover = path.replace("/videos/","/covers/").replace(".mp4",".jpg")
        val video = app.mediaRecovery.access.local(path)
        val image = app.mediaRecovery.access.local(cover)
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("recovery-one-second.mp4").use { it.readBytes() }
        val store = CloudStore(app)
        val folder = File(app.cacheDir,id()).apply { mkdirs() }
        fun dir() = File(folder,id()).apply { mkdirs() }
        try {
            db.clearAllTables()
            video.parentFile!!.mkdirs()
            video.writeBytes(bytes)
            image.parentFile!!.mkdirs()
            image.outputStream().use {
                android.graphics.Bitmap.createBitmap(8,8,android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.JPEG,90,it)
            }
            val photo = image.readBytes()
            val row = db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId=work,downloadType="recovered",
                userName="合成",filePath=path,coverPath=cover,restoredFromFiles=true,exportCount=4,watched=true))
            val dao = db.mediaRecoveryDao()
            dao.insert(RecoverySession("session",1,1))
            dao.insert(RecoveryBatch("batch","operation","session",1,"[]","test",1))
            val input = com.blitz.downloader.model.RecoveryInputs(path,listOf(path),cover)
            dao.insert(RecoveryRecord(work,row,"batch",1,json.toJson(input)))
            db.videoTagDao().insert(VideoTagEntity(work,"旧标签"))
            val scope = Scope(false,false,false)
            val config = Config(Account("https://example.invalid/dav/","fixture","synthetic"),"test",scope,null,false,true,false)
            val pub = Publication(app.cloudClient(config.account) {},config.library)
            val target = config.destination
            Thread.sleep(1100)
            val plan = CloudSnapshot(app,target=target).scan(dir(),"test",scope,null)
            val first = pub.publish(plan,scope,null,pub.history(),dir())
            val catalog = checkNotNull(pub.committedCatalog)
            app.videoIndex.published(target,catalog,plan)
            val fast = CloudSnapshot(app,target=target,incremental=true)
            fast.scan(dir(),"test",scope,catalog)
            assertEquals(2,fast.reused)
            val forced = CloudSnapshot(app,target=target)
            forced.scan(dir(),"test",scope,catalog)
            assertEquals(0,forced.reused)
            CloudStore.transfer.lock()
            try {
                store.save(config,first.versionId)
                store.pause()
            } finally { CloudStore.transfer.unlock() }
            val actions = VideoStorage(app)
            val ids = listOf(row)
            val preview = actions.run(ids,false)
            assertEquals(preview.skipped.toString(),1,preview.ready.size)
            assertArrayEquals(bytes,video.readBytes())
            VideoUse.acquire(path).use { assertTrue(actions.run(ids,false,preview.ready).ready.isEmpty()) }
            remote.mismatch = true
            assertTrue(actions.run(ids,false,preview.ready).ready.isEmpty())
            remote.mismatch = false
            video.writeBytes(bytes.clone().apply { this[0] = (this[0]+1).toByte() })
            assertTrue(actions.run(ids,false,preview.ready).ready.isEmpty())
            assertTrue(video.isFile)
            video.writeBytes(bytes)
            val result = actions.run(ids,false,preview.ready)
            assertEquals(result.skipped.toString(),bytes.size.toLong(),result.bytes)
            assertFalse(video.exists())
            assertArrayEquals(photo,image.readBytes())
            val saved = db.downloadedVideoDao().getByRowId(row)!!
            assertEquals(4,saved.exportCount)
            assertTrue(saved.watched)
            assertEquals(work,saved.awemeId)
            assertEquals(path,saved.filePath)
            assertEquals(json.toJson(input),dao.provenance(work)!!.inputsJson)
            assertEquals(listOf("旧标签"),db.videoTagDao().getTagsForVideo(work))
            db.videoTagDao().insert(VideoTagEntity(work,"新增标签"))
            val next = CloudSnapshot(app,target=target,incremental=true).scan(dir(),"test",scope,catalog)
            assertTrue(next.catalog.items.single().cloudOnly)
            assertEquals(2,next.catalog.items.single().tagKeys.size)
            assertTrue(next.sources.isEmpty())
            assertEquals(listOf(path,cover),next.cloudPaths[work])
            val reads = remote.mediaRead
            val requests = remote.mediaRequests.toList()
            remote.outage = true
            val second = Publication(app.cloudClient(config.account) {},"test").publish(next,scope,null,pub.history(),dir(),incremental=true)
            assertEquals(requests,remote.mediaRequests.toList())
            remote.outage = false
            store.prefs.edit().putString("head",second.versionId).commit()
            assertEquals(reads,remote.mediaRead)
            VideoCache.clear(app)
            CloudVideo.open(app,work,true).use { source ->
                val block = ByteArray(12)
                assertEquals(12,source.readAt(5,block,0,12))
                assertArrayEquals(bytes.copyOfRange(5,17),block)
                assertEquals(-1,source.readAt(bytes.size.toLong(),block,0,1))
                val player = android.media.MediaPlayer()
                val texture = android.graphics.SurfaceTexture(false)
                val surface = android.view.Surface(texture)
                val rendered = java.util.concurrent.CountDownLatch(1)
                texture.setOnFrameAvailableListener { rendered.countDown() }
                try {
                    player.setSurface(surface)
                    player.setDataSource(source)
                    player.prepare()
                    assertTrue(player.duration > 0)
                    player.start()
                    assertTrue("没有解码出首帧",rendered.await(10,java.util.concurrent.TimeUnit.SECONDS))
                } finally { player.release(); surface.release(); texture.release() }
            }
            val cached = remote.mediaRead
            val files = com.blitz.downloader.download.MediaExportManager.resolveExportFiles(listOf(saved),cloudSelection=setOf(row))
            val cloud = files.single()
            assertTrue(cloud.cloud)
            assertArrayEquals(bytes,cloud.open().use { it.readBytes() })
            assertEquals(cached,remote.mediaRead)
            val local = File(folder,"local.mp4").apply { writeBytes(bytes) }
            val mixed = listOf(cloud,cloud.copy(file=local,entryName="local.mp4",awemeId="other",documentSource=null,cloud=false))
            val events = java.util.concurrent.atomic.AtomicInteger()
            val server = com.blitz.downloader.net.LanFileServer(mixed,true) { events.incrementAndGet() }
            try {
                val port = server.start(0)
                val base = "http://127.0.0.1:$port"
                val root = base + server.entryPath
                fun get(url: String): ByteArray = java.net.Socket("127.0.0.1",port).use { socket ->
                    socket.soTimeout = 5000
                    socket.getOutputStream().write("GET ${url.removePrefix(base)} HTTP/1.0\r\nHost: localhost\r\n\r\n".toByteArray())
                    val response = socket.getInputStream().readBytes()
                    val index = response.toString(Charsets.ISO_8859_1).indexOf("\r\n\r\n")
                    response.copyOfRange(index+4,response.size)
                }
                assertFalse(get("$base/").decodeToString().contains("all.zip"))
                assertTrue(get(root).decodeToString().contains(server.entryPath + "all.zip"))
                assertArrayEquals(bytes,get(root+"f?i=0"))
                java.util.zip.ZipInputStream(get(root+"all.zip").inputStream()).use { zip ->
                    repeat(2) { assertNotNull(zip.nextEntry); assertArrayEquals(bytes,zip.readBytes()) }
                    assertNull(zip.nextEntry)
                }
                assertEquals(2,events.get())
            } finally { server.stop() }
            VideoCache.clear(app)
            assertEquals(0L,VideoCache.size(app))
            val back = actions.run(ids,true)
            assertEquals(back.skipped.toString(),1,back.ready.size)
            video.writeText("同名文件")
            assertTrue(actions.run(ids,true,back.ready).ready.isEmpty())
            assertEquals("同名文件",video.readText())
            check(video.delete())
            val done = actions.run(ids,true,back.ready)
            assertEquals(done.skipped.toString(),1,done.ready.size)
            assertArrayEquals(bytes,video.readBytes())
            assertFalse(app.videoIndex.link(saved)!!.released)
        } finally {
            store.save(null)
            video.delete()
            image.delete()
            folder.deleteRecursively()
            app.cloudFixture = null
            db.clearAllTables()
        }
    }
}

class CloudRestartTest {
    @Test fun verifyAfterRestart() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RecoveryValidationApp
        assertEquals(listOf("旅行"),app.database.videoTagDao().getTagsForVideo("v"))
        assertTrue(app.database.downloadedVideoDao().getByAwemeId("v")!!.watched)
        assertFalse(File(CloudStore(app).root,"restore-log").exists())
        assertTrue(CloudRestore(app).rollback.exists())
    }
}

class CloudDeviceTest {
    @get:Rule(order = 0) val selection: org.junit.rules.TestRule = BackupSelectionRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as RecoveryValidationApp
    // 从合成版本另建旧格式网盘，旧版连 JPG 一起加密且完成标记没有 diagnosticImages。
    private fun legacyCopy(source: MemoryDav, version: Version, key: RecoveryKey, dir: File): Publication {
        val remote = MemoryDav()
        remote.data.putAll(source.data.filterKeys { "/commits/" !in it || it.endsWith("/" + version.commit.name) })
        val pub = Publication(WebDav(Account("https://example.invalid/dav/","legacy","fixture"),
            OkHttpClient.Builder().addInterceptor(remote)),"demo")
        val c = version.commit
        val prefix = "/dav/" + pub.base
        val plain = File(dir,"legacy-plain")
        val cipher = File(dir,"legacy-cipher")
        val restore = requireNotNull(c.restore)
        cipher.writeBytes(remote.data.getValue(prefix + restore.path))
        key.decrypt(cipher,plain,pub.base + restore.path)
        val map = json.fromJson(plain.readText(),RestoreMap::class.java)
        fun seal(path: String): Ref {
            key.encrypt(plain,cipher,pub.base + path)
            remote.data[prefix + path] = cipher.readBytes()
            return Ref(path,cipher.length(),cipher.digest().sha256)
        }
        val entries = map.attachments.map {
            if (it.encrypted && it.ref.path.startsWith("versions/${c.versionId}/")) it else {
                val raw = remote.data.getValue(prefix + it.ref.path)
                if (it.encrypted) {
                    cipher.writeBytes(raw)
                    key.decrypt(cipher,plain,pub.base + it.ref.path)
                } else plain.writeBytes(raw)
                it.copy(ref = seal("versions/${c.versionId}/attachments/${id()}.enc"))
            }
        }
        plain.writeText(json.toJson(map.copy(attachments = entries)))
        val old = c.copy(restore = seal(restore.path),attachments = entries.map { it.ref },
            diagnosticImages = null,inheritedAttachments = null)
        val marker = json.toJsonTree(old).asJsonObject.apply { remove("diagnosticImages") }
        remote.data[prefix + "commits/" + c.name] = marker.toString().toByteArray()
        return pub
    }

    @Test fun homeDiagnosticPreviewAndKeyImport() = runBlocking<Unit> {
        check(app.packageName.endsWith(".recoveryvalidation"))
        val db = app.database
        db.clearAllTables()
        val dir = File(app.cacheDir,id()).apply { mkdirs() }
        val source = RecoveryMediaAccess(app,File(dir,"source"))
        val movie = inst.context.assets.open("recovery-one-second.mp4").use { it.readBytes() }
        val photo = java.io.ByteArrayOutputStream().apply {
            android.graphics.Bitmap.createBitmap(24,24,android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.JPEG,95,this)
        }.toByteArray()
        val image = DiagnosticStorage.picture("图0",photo,"auto",0)
        val uuids = List(4) { id() }
        try {
            for ((i,uuid) in uuids.withIndex()) {
                val work = "video$i"
                val path = "Download/bDouyin/videos/$work.mp4"
                source.local(path).apply { parentFile!!.mkdirs(); writeBytes(movie) }
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId=work,downloadType="post",
                    userName="测试",filePath=path))
                DiagnosticStorage.archive(app).publish(Snapshot(uuid,work,"test","test",listOf(InputPart(image=image)),
                    emptyMap(),emptyMap(),emptyMap(),null,emptyList(),emptyMap(),emptyMap(),emptyList(),emptyMap(),
                    null,emptyList(),"{}",emptyList()),pictures=mapOf(image.path to photo))
                db.videoAiAnalysisDao().insert(VideoAiAnalysisEntity(awemeId=work,provider="test",model="test",
                    profileVersion=1,succeeded=true,createdAtMillis=1,analysisUuid=uuid))
            }
            val memory = MemoryDav()
            val account = Account("https://example.invalid/dav/","test","fixture")
            val pub = Publication(WebDav(account,OkHttpClient.Builder().addInterceptor(memory),home = true),"demo")
            val scope = Scope(true,true,true)
            val plan = CloudSnapshot(app,source,"home-fixture",true,BackupTarget.HOME)
                .scan(File(dir,id()).apply { mkdirs() },"demo",scope,null)
            assertEquals(4,plan.sources.size)
            assertEquals(4,plan.diagnostics.count { it.image != null })
            assertTrue(memory.data.isEmpty())
            for (entries in plan.diagnostics.groupBy { it.uuid }.values) {
                assertFalse(verifyDiagnosticStamp(BackupTarget.HOME,"before","after",entries,{}) {
                    DiagnosticStorage.archive(app).readManifest(entries.first().uuid,entries.first().work).second
                })
            }
            val exported = RecoveryKey.generate().export()
            val key = RecoveryKey.parse(exported)
            val commit = pub.publish(plan,scope,key,pub.history(),dir,incremental=true)
            assertEquals(key.keyId,commit.keyId)
            assertEquals(1,commit.diagnosticImages!!.distinct().size)
            assertNotNull(commit.database)
            assertNotNull(commit.restore)
        } finally {
            db.clearAllTables()
            for (uuid in uuids) File(DiagnosticStorage.root(app),uuid).deleteRecursively()
            dir.deleteRecursively()
        }
    }

    @Test fun publishAndRestore() = runBlocking<Unit> {
        check(app.packageName.endsWith(".recoveryvalidation"))
        app.database.clearAllTables()
        val dir = File(app.cacheDir,id()).apply { mkdirs() }
        val store = CloudStore(app)
        val destination = Account("https://example.invalid/dav/","synthetic","test-secret")
        val config = Config(destination,"test",Scope(false,false,false),null,true,true,true)
        CloudStore.transfer.lock()
        try {
            store.save(config)
            store.onTagsChanged()
            store.pause()
            assertTrue(store.prefs.getBoolean("paused",false))
            assertEquals(config.generation,CloudStore(app).config()!!.generation)
            assertNull(store.testedAccount())
            val queue = store.prefs.all
            app.cloudFixture = MemoryDav()
            try {
                store.testAndRemember(Account("https://example.invalid/other/","another","other-password"))
                assertEquals("another",CloudStore(app).testedAccount()!!.user)
                assertEquals(destination.user,CloudStore(app).config()!!.account.user)
                assertEquals(queue,store.prefs.all)
            } finally { app.cloudFixture = null }
            assertFalse(File(store.root,"account").readBytes().decodeToString().contains("test-secret"))
            store.prefs.edit().putLong("success",123L).commit()
            val changed = Config(Account("https://example.invalid/next/","user","test"),"test",config.scope,null,false,false,false)
            store.save(changed)
            assertNull(store.testedAccount())
            assertFalse(store.prefs.contains("success"))
            assertNotEquals(config.destination,changed.destination)
            store.save(null)
            assertNull(store.config())
        } finally { CloudStore.transfer.unlock() }
        val source = RecoveryMediaAccess(app,File(dir,"a"))
        val target = RecoveryMediaAccess(app,File(dir,"b"))
        val db = app.database
        val movie = inst.context.assets.open("recovery-one-second.mp4").use { it.readBytes() }
        val photo = java.io.ByteArrayOutputStream().apply {
            android.graphics.Bitmap.createBitmap(24,24,android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.JPEG,95,this)
        }.toByteArray()
        val root = "Download/bDouyin/"
        val video = root + "videos/a.mp4"
        val cover = root + "covers/a.jpg"
        val first = root + "images/set_01.jpg"
        val live = root + "images/set_01.mp4"
        val second = root + "images/set_02.jpg"
        for (path in listOf(video,cover,first,live,second)) {
            val f = source.local(path)
            f.parentFile!!.mkdirs()
            f.writeBytes(if (path.endsWith("mp4")) movie else photo)
        }
        db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId="v",downloadType="post",userName="甲",
            filePath=video,coverPath=cover,watched=true,exportCount=2))
        db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId="i",downloadType="post",userName="乙",
            filePath=first,coverPath=first,mediaType="image",hasLivePhoto=true))
        val recovered = db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId="r",downloadType="recovered",
            userName="丙",filePath=first,mediaType="image",restoredFromFiles=true))
        val dao = db.mediaRecoveryDao()
        dao.insert(RecoverySession("session",1,1))
        dao.insert(RecoveryBatch("batch","operation","session",1,"[]","test",1))
        val inputs = com.blitz.downloader.model.RecoveryInputs(first,listOf(first,live,second))
        dao.insert(RecoveryRecord("r",recovered,"batch",1,json.toJson(inputs)))
        val uuid = id()
        val image = DiagnosticStorage.picture("图0",photo,"auto",0)
        DiagnosticStorage.archive(app).publish(Snapshot(uuid,"v","test","test",listOf(InputPart(image=image)),
            emptyMap(),emptyMap(),emptyMap(),null,emptyList(),emptyMap(),emptyMap(),emptyList(),emptyMap(),
            null,emptyList(),"{}",emptyList()),pictures=mapOf(image.path to photo))
        db.videoAiAnalysisDao().insert(VideoAiAnalysisEntity(awemeId="v",provider="test",model="test",
            profileVersion=1,succeeded=true,createdAtMillis=1,analysisUuid=uuid))
        db.openHelper.writableDatabase.execSQL("INSERT INTO batch_analysis_session VALUES ('x',1,'[]',0,'Cookie=fixture-secret',0)")
        val memory = MemoryDav()
        val account = Account("https://example.org/dav/","test","fixture-secret")
        val pub = Publication(WebDav(account,OkHttpClient.Builder().addInterceptor(memory)),"demo")
        val key = RecoveryKey.generate()
        val scope = Scope(true,true,false)
        suspend fun scan() = CloudSnapshot(app,source).scan(File(dir,id()).apply { mkdirs() },"demo",scope,pub.history().latest?.catalog)
        source.local(live).delete()
        val withoutLive = scan()
        assertEquals(setOf("i","r"),withoutLive.gaps.map { it.work }.toSet())
        assertEquals(setOf("v"),withoutLive.sources.keys)
        assertTrue(runCatching { withoutLive.requireApproved(emptySet()) }.exceptionOrNull() is Problem)
        source.local(live).writeBytes(movie)
        val peak = java.util.concurrent.atomic.AtomicLong(android.os.Debug.getPss())
        val sampler = kotlin.concurrent.thread(isDaemon = true) {
            while (!Thread.interrupted()) {
                peak.set(maxOf(peak.get(),android.os.Debug.getPss()))
                try { Thread.sleep(50) } catch (_: InterruptedException) { break }
            }
        }
        try {
            val plan = scan()
            assertEquals(listOf(first,live,second),plan.sources.getValue("r").map { it.original })
            assertNull(plan.catalog.items.single { it.id == "r" }.downloadedAtMs)
            val empty = pub.history()
            assertFalse(json.toJson(plan.catalog).contains("fixture-secret"))
            // 还原旧版只记摘要和路径的检查点，再模拟所有加密附件已上传、恢复映射尚未写完。
            val resumeDav = MemoryDav()
            val retry = Publication(WebDav(account,OkHttpClient.Builder().addInterceptor(resumeDav)),"demo")
            val prefs = app.getSharedPreferences("fixture-resume",0)
            val legacy = plan.unique.first().member.ref
            val legacyPath = "/dav/" + retry.base + legacy.path
            resumeDav.data[legacyPath] = plan.unique.first().open().use { it.readBytes() }
            prefs.edit().clear().putString("verified:" + legacy.sha256,json.toJson(legacy)).commit()
            fun journal() = TransferJournal(prefs) { check(it.commit()) }
            val pending = journal().begin("original",plan,null)
            resumeDav.fail = "/restore.enc"
            var initialFiles: Int? = null
            val interruption = runCatching {
                retry.publish(plan,scope,key,empty,dir,journal = journal(),version = pending) { status ->
                    if (initialFiles == null) initialFiles = status.files
                }
            }
            assertTrue(interruption.exceptionOrNull() is java.io.IOException)
            assertEquals(1,initialFiles)
            assertTrue("GET $legacyPath" in resumeDav.mediaRequests)
            assertFalse("PUT $legacyPath" in resumeDav.mediaRequests)
            val encryptedFiles = resumeDav.data.keys.filter { it.endsWith(".enc") }
            assertTrue(encryptedFiles.any { "/attachments/" in it })
            val fresh = scan()
            assertEquals(pending,journal().begin("original",fresh,null))
            resumeDav.fail = ""
            val resumed = retry.publish(fresh,scope,key,empty,dir,journal = journal(),version = pending)
            assertEquals(encryptedFiles.toSet(),(resumed.attachments + resumed.database!!).map { "/dav/" + retry.base + it.path }.toSet())
            assertEquals(1,resumeDav.mediaRequests.count { it == "GET $legacyPath" })
            assertNotEquals(pending,journal().begin("different",fresh,null))
            assertNull(journal().privateFile("database"))
            prefs.edit().clear().commit()
            memory.fail = "/catalog.json"
            assertTrue(runCatching { pub.publish(plan,scope,key,empty,dir) }.isFailure)
            assertNull(pub.history().latest)
            memory.fail = ""
            val verified = memory.media
            pub.publish(scan(),scope,key,empty,dir)
            assertEquals(verified,memory.media)
            val sent = memory.uploaded
            db.videoTagDao().insert(VideoTagEntity("v","旅行"))
            val mediaRequests = memory.mediaRequests.toList()
            val parent = pub.history()
            val tags = CloudSnapshot(app,source).tags(File(dir,id()).apply { mkdirs() },parent.latest!!.catalog,
                scope,pub.tagInput(parent.latest!!,key,dir))
            val tagged = pub.publish(tags,scope,key,parent,dir,incremental=true)
            assertEquals(parent.latest!!.commit.fullBase(),tagged.tagBase)
            assertEquals(parent.latest!!.commit.attachments,tagged.inheritedAttachments)
            assertEquals(mediaRequests,memory.mediaRequests.toList())
            assertEquals(verified,memory.media)
            val delta = memory.uploaded - sent
            // 仅独立验证包中的合成版本，用于在另一台空白模拟器回放。
            File(app.noBackupFilesDir,"synthetic-dav").writeText(json.toJson(memory.data))
            File(app.noBackupFilesDir,"synthetic-key").writeText(key.export())
            val latest = pub.history(latestOnly=true).latest!!
            pub.history(latestOnly=true).writable()
            val beforeFailure = pub.history()
            val fork = History(beforeFailure.names + "2-other.json",listOf(latest),latestOnly=true)
            assertTrue(runCatching { fork.writable() }.isFailure)
            for (step in listOf("/database.enc","/attachments/","/restore.enc","/commits/")) {
                memory.fail = step
                assertTrue(runCatching { pub.publish(scan(),scope,key,beforeFailure,dir) }.isFailure)
                assertEquals(latest,pub.history().latest)
            }
            memory.fail = ""
            assertTrue(runCatching { pub.publish(scan(),scope,key,empty,dir) }.isFailure)
            val broken = "/dav/v1/demo/commits/3-incomplete.json"
            memory.data[broken] = "{".toByteArray()
            assertEquals(1,pub.history().skipped)
            assertEquals(latest,pub.history().latest)
            memory.data.remove(broken)
            val oldFile = source.local(video)
            oldFile.delete()
            assertTrue(scan().catalog.items.single { it.id == "v" }.cloudOnly)
            oldFile.writeBytes(movie)
            assertEquals(2L,latest.commit.sequence)
            assertEquals(listOf("image","live","image"),latest.catalog.items.single { it.id=="i" }.members.map { it.role })

            source.local(second).delete()
            val partial = scan()
            assertEquals(setOf("i","r"),partial.gaps.map { it.work }.toSet())
            assertTrue(partial.gaps.all { it.keepPrevious })
            for (work in listOf("i","r")) {
                val previous = latest.catalog.items.single { it.id == work }
                assertEquals(previous.copy(cloudOnly=true),partial.catalog.items.single { it.id == work })
                assertFalse(partial.sources.containsKey(work))
            }
            source.local(second).writeBytes(photo)
            val restore = CloudRestore(app,target)
            val interrupted = target.local("Download/bDouyin/videos/interrupted.mp4")
            interrupted.parentFile!!.mkdirs()
            interrupted.writeBytes(movie)
            val log = mapOf("files" to listOf(mapOf("path" to interrupted.path,"digest" to interrupted.digest())))
            File(store.root,"restore-log").writeText(json.toJson(log))
            CloudRestore(app,target).recoverInterrupted()
            assertFalse(interrupted.exists())
            target.local(video).apply { parentFile!!.mkdirs(); writeText("existing") }
            val noPermission = CloudRestore(app,RecoveryMediaAccess(app,File(dir,"revoked"),documentTree = { null }))
            assertTrue(runCatching { noPermission.prepare(pub,latest,false,null) }.isFailure)
            val fullDisk = CloudRestore(app,target) { 0 }
            assertTrue(runCatching { fullDisk.prepare(pub,latest,false,null) }.exceptionOrNull() is Problem)
            val wrong = File(dir,"wrong.db")
            plan.database!!.copyTo(wrong)
            SQLiteDatabase.openDatabase(wrong.path,null,SQLiteDatabase.OPEN_READWRITE).use { it.version = 47 }
            assertTrue(runCatching { wrong.verifyCloudDatabase() }.exceptionOrNull() is Problem)
            val remote = "/dav/" + pub.base + latest.commit.restore!!.path
            val original = memory.data.getValue(remote)
            memory.data[remote] = original.copyOf(original.size-1)
            assertTrue(runCatching { restore.prepare(pub,latest,true,key) }.isFailure)
            memory.data[remote] = original
            assertEquals("existing",target.local(video).readText())
            val only = restore.prepare(pub,latest,false,null)
            restore.apply(only)
            assertTrue(db.downloadedVideoDao().getByAwemeId("v")!!.watched)
            assertTrue(runCatching { restore.prepare(pub,latest,true,RecoveryKey.generate()) }.isFailure)
            File(DiagnosticStorage.root(app),uuid).deleteRecursively()
            val imageRef = latest.commit.diagnosticImages!!.single()
            assertArrayEquals(photo,memory.data.getValue("/dav/" + pub.base + imageRef.path))
            val legacyPub = legacyCopy(memory,parent.latest!!,key,dir)
            val old = legacyPub.history().latest!!
            assertNull(old.commit.diagnosticImages)
            val oldPlan = restore.prepare(legacyPub,old,true,key)
            assertArrayEquals(photo,oldPlan.placements.single { it.target.path.endsWith(image.path) }.stage.readBytes())
            oldPlan.directory.deleteRecursively()
            val damaged = restore.prepare(pub,latest,true,key)
            damaged.placements.last().stage.writeText("broken")
            assertTrue(runCatching { restore.apply(damaged) }.isFailure)
            assertFalse(damaged.placements.first().target.exists())
            assertEquals("existing",target.local(video).readText())
            assertEquals(listOf("旅行"),db.videoTagDao().getTagsForVideo("v"))
            val prepared = restore.prepare(pub,latest,true,RecoveryKey.parse(key.export()))
            assertEquals(1,prepared.conflicts)
            assertFalse(prepared.database!!.readBytes().decodeToString().contains("fixture-secret"))
            val info = prepared.database.verifyCloudDatabase()
            assertEquals(3L,info.counts["downloaded_videos"])
            db.videoTagDao().deleteAllForVideo("v")
            restore.apply(prepared)
            assertEquals("existing",target.local(video).readText())
            assertTrue(DiagnosticStorage.archive(app).open(uuid,"v").issues.isEmpty())
            assertTrue(restore.rollback.verifyCloudDatabase().counts["video_tags"] == 0L)
            val installed = app.getDatabasePath(AppDatabase.DB_NAME)
            installed.verifyCloudDatabase()
            SQLiteDatabase.openDatabase(installed.path,null,SQLiteDatabase.OPEN_READONLY).use { sql ->
                assertEquals("旅行",sql.rows("SELECT tagName FROM video_tags") { getString(0) }.single())
                val path = sql.rows("SELECT filePath FROM downloaded_videos WHERE watched=1 AND exportCount=2") { getString(0) }.single()
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(target.local(path).path)
                    assertTrue(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() > 0)
                } finally { retriever.release() }
            }
            Log.i("CloudFixture","first=$sent delta=" + delta + " media=$verified pssKiB=" + peak.get())
        } finally { sampler.interrupt() }
    }
}


class CloudReceiverTest {
    @Test fun freshDevice() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RecoveryValidationApp
        val fixture = File(app.noBackupFilesDir,"synthetic-dav")
        val memory = MemoryDav()
        fixture.reader().use { com.google.gson.JsonParser.parseReader(it) }.asJsonObject.entrySet().forEach { (path,value) ->
            memory.data[path] = json.fromJson(value,ByteArray::class.java)
        }
        val key = RecoveryKey.parse(File(app.noBackupFilesDir,"synthetic-key").readText())
        val dav = WebDav(Account("https://example.invalid/dav/","synthetic","fixture"),
            OkHttpClient.Builder().addInterceptor(memory))
        val pub = Publication(dav,"demo")
        val page = pub.restorePage()
        assertEquals(2,page.markers.size)
        val selected = pub.loadVersion(page.markers.first())
        assertEquals(page.markers.last().fullBase(),selected.commit.tagBase)
        val access = RecoveryMediaAccess(app,File(app.noBackupFilesDir,"receiver"))
        val restore = CloudRestore(app,access)
        assertNull(app.database.downloadedVideoDao().getByAwemeId("v"))
        restore.apply(restore.prepare(pub,selected,false,null))
        assertNull(app.database.downloadedVideoDao().getByAwemeId("v"))
        val plan = restore.prepare(pub,selected,true,key)
        assertEquals(0,plan.missing)
        restore.apply(plan)
        val installed = app.getDatabasePath(AppDatabase.DB_NAME)
        assertEquals(3L,installed.verifyCloudDatabase().counts["downloaded_videos"])
        SQLiteDatabase.openDatabase(installed.path,null,SQLiteDatabase.OPEN_READONLY).use { sql ->
            val uuid = sql.rows("SELECT analysisUuid FROM video_ai_analysis") { getString(0) }.single()
            assertTrue(DiagnosticStorage.archive(app).open(uuid,"v").issues.isEmpty())
            assertEquals("旅行",sql.rows("SELECT tagName FROM video_tags") { getString(0) }.single())
            val input = sql.rows("SELECT inputsJson FROM media_recovery_record") {
                json.fromJson(getString(0),com.blitz.downloader.model.RecoveryInputs::class.java)
            }.single()
            assertEquals(listOf("set_01.jpg","set_01.mp4","set_02.jpg"),input.members.map { access.local(it).name })
            assertEquals(selected.catalog.items.single { it.id == "r" }.members.map { it.ref.digest },
                input.members.map { access.local(it).digest() })
            val path = sql.rows("SELECT filePath FROM downloaded_videos WHERE watched=1 AND exportCount=2") { getString(0) }.single()
            assertTrue(access.videoSize(path)!!.width > 0)
        }
        assertEquals(0L,memory.uploaded)
    }
}

class CloudShortcutTest {
    @get:Rule(order = 0) val selection: org.junit.rules.TestRule = BackupSelectionRule()
    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    @Test fun manageBacksUpNewFilesAndShowsForegroundProgress() = runBlocking<Unit> {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        val permissions = MediaPermissions.requiredPermissions().toMutableList()
        if (android.os.Build.VERSION.SDK_INT >= 33) permissions.add(android.Manifest.permission.POST_NOTIFICATIONS)
        permissions.forEach { instrument.uiAutomation.grantRuntimePermission(app.packageName, it) }
        val store = CloudStore(app)
        val account = Account("https://example.invalid/dav/", "fixture", "synthetic")
        val remote = MemoryDav()
        val release = java.util.concurrent.CountDownLatch(1)
        val db = app.database
        val path = "Download/bDouyin/videos/shortcut.mp4"
        val file = app.mediaRecovery.access.local(path)
        val manager = app.getSystemService(NotificationManager::class.java)
        fun notice() = manager.activeNotifications.firstOrNull { it.id == BackupNotification.ID }?.notification
        fun awaitDone(request: Long) = compose.waitUntil(30000) {
            check(!store.prefs.getBoolean("paused", false)) { store.prefs.getString("state","").orEmpty() }
            store.prefs.getLong("done", 0) >= request && notice() == null
        }
        val button = compose.onNodeWithContentDescription("备份新文件到网盘")
        app.cloudFixture = remote
        try {
            db.clearAllTables()
            store.save(null)
            store.testAndRemember(account)
            assertEquals(QuickBackup.SETUP, store.backupChanges())
            assertFalse(store.prefs.contains("request"))
            ActivityScenario.launch<MainActivity>(MainActivity.intentFor(app, MainActivity.TAB_MANAGE)).use { screen ->
                button.assertIsDisplayed()
                screen.onActivity { activity ->
                    val toolbar = activity.findViewById<androidx.appcompat.widget.Toolbar>(com.blitz.downloader.R.id.toolbarManage)
                    val action = toolbar.findViewById<android.view.View>(com.blitz.downloader.R.id.actionCloudBackup)
                    val search = toolbar.menu.findItem(com.blitz.downloader.R.id.action_search)
                    assertTrue(search.expandActionView())
                    assertFalse(action.isShown)
                    assertTrue(search.collapseActionView())
                }
                button.assertIsDisplayed().performClick()
                compose.waitUntil(10000) {
                    compose.onAllNodesWithText("测试读写连接").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                compose.onNodeWithText("返回").performClick()
                compose.onNodeWithText("关闭").performClick()
                store.save(Config(account, "shortcut", Scope(false,false,false), null, true, false, false))
                awaitDone(1)
                val before = store.prefs.getLong("request", 0)
                file.parentFile!!.mkdirs()
                file.writeBytes(instrument.context.assets.open("recovery-one-second.mp4").use { it.readBytes() })
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId="shortcut", userName="合成作者",
                    downloadType="post", filePath=path))
                app.videoTagRepository.ensureCollectFolderTagLinked("shortcut","收藏夹")
                // 下载、自动关联收藏夹和重开管理页都不应请求备份。
                screen.recreate()
                button.assertIsDisplayed()
                assertEquals(before,store.prefs.getLong("request",0))
                assertEquals(BackupAction.START,store.action())
                assertEquals(0L,remote.media)
                assertNull(notice())
                remote.beforeWrite = { check(release.await(30, java.util.concurrent.TimeUnit.SECONDS)) }
                button.assertIsDisplayed().performClick()
                compose.waitUntil(20000) {
                    notice()?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.contains("上传") == true
                }
                val progress = checkNotNull(notice())
                assertEquals(100, progress.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
                assertTrue(progress.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("已核验 0/1"))
                assertFalse(progress.extras.toString().contains("合成作者"))
                assertEquals(QuickBackup.BUSY, store.backupChanges())
                assertEquals(before + 1, store.prefs.getLong("request",0))
                progress.contentIntent.send()
                compose.waitUntil(10000) {
                    compose.onAllNodesWithText("暂停").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                compose.onNodeWithText("关闭").performClick()
                release.countDown()
                awaitDone(before + 1)
                assertEquals(file.length(), remote.media)
                val pub = Publication(app.cloudClient(account) {}, "shortcut")
                assertEquals(2, pub.history().versions.size)
                button.performClick()
                awaitDone(before + 2)
                assertEquals(2, pub.history().versions.size)
                assertEquals(file.length(), remote.media)
                store.pause()
                assertEquals(QuickBackup.RESUMED, store.backupChanges())
                awaitDone(before + 3)
                assertEquals(2, pub.history().versions.size)
                val repo = app.videoTagRepository
                val rolledBack = runCatching {
                    repo.withTagEdits {
                        repo.createTag("撤销")
                        error("模拟编辑失败")
                    }
                }
                assertEquals("模拟编辑失败",rolledBack.exceptionOrNull()?.message)
                assertFalse("撤销" in repo.getAvailableTags())
                assertFalse(repo.setTagsAsUserEdit("shortcut", listOf("收藏夹")))
                val mediaRequests = remote.mediaRequests.toList()
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId="unbacked", userName="新作者",
                    downloadType="post",filePath="Download/bDouyin/videos/unbacked.mp4"))
                repo.withTagEdits {
                    repo.createTag("已看")
                    assertTrue(repo.setTagsAsUserEdit("shortcut", listOf("已看")))
                }
                awaitDone(before + 4)
                assertEquals(before + 4, store.prefs.getLong("request", 0))
                assertEquals(3, pub.history().versions.size)
                assertTrue(pub.history().versions.first().catalog.tags.any { it.name == "已看" })
                assertEquals("shortcut",pub.history().versions.first().catalog.items.single().id)
                assertEquals(VideoPlace.BACKED,app.videoIndex.place(db.downloadedVideoDao().getByAwemeId("shortcut")!!))
                assertEquals(mediaRequests,remote.mediaRequests.toList())
                assertEquals(file.length(), remote.media)
            }
            // 管理页退出后单独核对检查入口，避免后台页面的待绘制内容阻塞 Compose 同步。
            val mediaRequests = remote.mediaRequests.toList()
            val request = store.prefs.getLong("request",0)
            val success = store.prefs.getLong("success",0)
            remote.hashes = true
            ActivityScenario.launch(CloudActivity::class.java).use {
                compose.waitUntil(15000) {
                    compose.onAllNodes(hasText("完整性检查") and isEnabled())
                        .fetchSemanticsNodes(atLeastOneRootRequired=false).isNotEmpty()
                }
                compose.onNodeWithText("完整性检查").performScrollTo().performClick()
                compose.onNodeWithText("开始检查").performScrollTo().performClick()
                compose.waitUntil(15000) {
                    compose.onAllNodesWithText("完整性检查通过",substring=true)
                        .fetchSemanticsNodes(atLeastOneRootRequired=false).isNotEmpty()
                }
                val root = "/dav/v1/shortcut/versions/"
                repeat(8) { index -> remote.data[root+"orphan$index/database.enc"] = byteArrayOf(1,2) }
                remote.readOnly = true
                compose.onNodeWithText("清理预览").performScrollTo().performClick()
                compose.waitUntil(15000) {
                    compose.onAllNodesWithText("预计可清理 · 8 个文件",substring=true)
                        .fetchSemanticsNodes(atLeastOneRootRequired=false).isNotEmpty()
                }
                compose.onNodeWithText("下一页").performScrollTo().performClick()
                compose.onNodeWithText("versions/orphan7/database.enc").assertExists()
                compose.onNodeWithText("收起清理预览").performScrollTo().performClick()
                remote.changeAfterInventory = true
                assertTrue(runCatching { store.previewRetention { _,_ -> } }.isFailure)
                assertTrue(runCatching { store.previewRetention { _,_ -> throw kotlinx.coroutines.CancellationException() } }.isFailure)
                assertEquals(8,store.previewRetention { _,_ -> }.incomplete.size)
                remote.readOnly = false
            }
            assertEquals(mediaRequests,remote.mediaRequests.toList())
            assertEquals(request,store.prefs.getLong("request",0))
            assertEquals(success,store.prefs.getLong("success",0))
            assertEquals(3,Publication(app.cloudClient(account) {},"shortcut").history().versions.size)
        } finally {
            release.countDown()
            store.save(null)
            app.cloudFixture = null
            db.clearAllTables()
            file.delete()
        }
    }
}

class CloudQueueTest {
    @get:Rule(order = 0) val selection: org.junit.rules.TestRule = BackupSelectionRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<CloudActivity>()

    @Test fun oldSchedulesAreRetiredOnceWithoutLosingProgress() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        val store = CloudStore(app)
        val prefs = store.prefs
        val account = Account("https://example.invalid/dav/","fixture","synthetic")
        CloudStore.transfer.lock()
        try {
            store.save(null)
            val config = Config(account,"old",Scope(false,false,false),null,true,false,false)
            store.save(config)
            prefs.edit().remove("tagBackup").putBoolean("auto",true).putBoolean("manual",false)
                .putString("pending","checkpoint").commit()
            val epoch = prefs.getLong("epoch",0)
            store.migrateTagBackups()
            assertFalse(prefs.contains("auto"))
            assertTrue(prefs.getBoolean("tagBackup",false))
            assertEquals(epoch+1,prefs.getLong("epoch",0))
            assertEquals(BackupAction.RESUME,store.action())
            assertEquals("checkpoint",prefs.getString("pending",null))
            assertEquals(config.generation,store.config()!!.generation)
            store.onTagsChanged()
            assertEquals(QuickBackup.RESUMED,store.backupChanges())
            store.migrateTagBackups()
            assertEquals(BackupAction.PAUSE,store.action())
            assertEquals(1L,prefs.getLong("request",0))
            assertFalse(prefs.getBoolean("manual",true))
            prefs.edit().putBoolean("auto",false).remove("tagBackup").commit()
            store.migrateTagBackups()
            store.onTagsChanged()
            assertEquals(BackupAction.PAUSE,store.action())
            assertEquals(1L,prefs.getLong("request",0))
        } finally {
            store.save(null)
            CloudStore.transfer.unlock()
        }
    }

    @Test fun threeUploadsBatchVerificationAndFallback() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        app.database.clearAllTables()
        val dir = File(app.cacheDir,id()).apply { mkdirs() }
        val access = RecoveryMediaAccess(app,File(dir,"source"))
        for (i in 1..8) {
            val path = "Download/bDouyin/videos/parallel$i.mp4"
            val file = access.local(path)
            file.parentFile!!.mkdirs()
            file.writeBytes(ByteArray(80000) { i.toByte() })
            app.database.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId="parallel$i",userName="测试",downloadType="post",filePath=path))
        }
        val scope = Scope(false,false,false)
        val plan = CloudSnapshot(app,access).scan(dir,"parallel",scope,null)
        val account = Account("https://example.invalid/dav/","fixture","synthetic")
        fun pub(remote: MemoryDav) = Publication(WebDav(account,OkHttpClient.Builder().addInterceptor(remote)),"parallel")
        val remote = MemoryDav().apply { hashes = true }
        val concurrent = java.util.concurrent.atomic.AtomicInteger()
        val maximum = java.util.concurrent.atomic.AtomicInteger()
        val three = java.util.concurrent.CountDownLatch(3)
        remote.beforeWrite = {
            val current = concurrent.incrementAndGet()
            maximum.updateAndGet { maxOf(it,current) }
            three.countDown()
            check(three.await(5,java.util.concurrent.TimeUnit.SECONDS))
            Thread.sleep(20)
            concurrent.decrementAndGet()
        }
        val service = pub(remote)
        var last: PublishProgress? = null
        service.publish(plan,scope,null,service.history(),dir) { last = it }
        assertEquals(3,maximum.get())
        assertTrue(remote.batchSize >= 8)
        assertEquals(640000L,remote.media)
        assertEquals(0L,remote.mediaRead)
        assertEquals(8,last!!.files)
        assertEquals(8,last!!.uploaded)
        assertEquals(640000L,last!!.sent)
        assertEquals(1,service.history().versions.size)
        val damaged = MemoryDav().apply { hashes = true; mismatch = true }
        val bad = pub(damaged)
        assertTrue(runCatching { bad.publish(plan,scope,null,bad.history(),dir) }.exceptionOrNull() is Problem)
        assertNull(bad.history().latest)
        val offline = MemoryDav().apply { hashes = true; outage = true }
        val fallback = pub(offline)
        fallback.publish(plan,scope,null,fallback.history(),dir)
        assertEquals(640000L,offline.mediaRead)
        assertEquals(1,fallback.history().versions.size)
    }

    @Test fun resumeDuringUploadKeepsVerifiedMediaAndEncryptedSnapshot() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        val db = app.database
        db.clearAllTables()
        val store = CloudStore(app)
        val prefs = store.prefs
        val remote = MemoryDav()
        app.cloudFixture = remote
        val account = Account("https://example.invalid/dav/","fixture","synthetic")
        val config = Config(account,"resume",Scope(true,false,false),RecoveryKey.generate().export(),false,false,false)
        val blocks = List(2) { java.util.concurrent.CountDownLatch(1) }
        val releases = List(2) { java.util.concurrent.CountDownLatch(1) }
        fun stopAt(i: Int) {
            blocks[i].countDown()
            check(releases[i].await(20,java.util.concurrent.TimeUnit.SECONDS))
        }
        val started = java.util.concurrent.atomic.AtomicInteger()
        remote.beforeWrite = {
            if (started.incrementAndGet() == 2) stopAt(0)
            if (blocks[1].count > 0 && remote.data.keys.any { it.endsWith("/database.enc") }) stopAt(1)
        }
        suspend fun pauseAt(i: Int) {
            check(blocks[i].await(25,java.util.concurrent.TimeUnit.SECONDS)) { prefs.getString("state","").orEmpty() }
            if (i == 0) kotlinx.coroutines.withTimeout(10000) {
                while (prefs.getInt("files",0) != 1) kotlinx.coroutines.delay(50)
            }
            assertEquals(BackupAction.PAUSE,store.action())
            val request = prefs.getLong("request",0)
            store.perform(BackupAction.START)
            assertEquals(request,prefs.getLong("request",-1))
            assertEquals(BackupAction.RESUME,store.perform(BackupAction.PAUSE))
            releases[i].countDown()
            kotlinx.coroutines.withTimeout(10000) { CloudStore.transfer.lock() }
            CloudStore.transfer.unlock()
            assertEquals("已暂停",prefs.getString("state",null))
        }
        suspend fun waitDone() {
            kotlinx.coroutines.withTimeout(30000) {
                while (prefs.getLong("done",-1) != prefs.getLong("request",0)) {
                    check(!prefs.getBoolean("paused",false)) { prefs.getString("state","").orEmpty() }
                    kotlinx.coroutines.delay(100)
                }
            }
        }
        try {
            for (i in 1..2) {
                val path = "Download/bDouyin/videos/resume$i.mp4"
                val file = app.mediaRecovery.access.local(path)
                file.parentFile!!.mkdirs()
                file.writeBytes(ByteArray(80000) { i.toByte() })
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId="resume$i",userName="测试",downloadType="post",filePath=path))
            }
            store.save(config)
            pauseAt(0)
            assertEquals(1,prefs.getInt("files",0))
            assertEquals(80000L,prefs.getLong("bytes",0))
            val first = remote.data.keys.single { "/media/" in it }
            val secondStart = remote.mediaRequests.size
            CloudStore(app).enqueue()
            pauseAt(1)
            assertFalse(remote.mediaRequests[secondStart].endsWith(first))
            assertEquals(3,prefs.getInt("files",0))
            val version = prefs.getString("version",null)
            CloudStore(app).enqueue()
            waitDone()
            assertEquals(160000L,remote.media)
            assertEquals(remote.media,remote.mediaRead)
            assertEquals(1,remote.data.keys.count { it.endsWith("/database.enc") })
            assertEquals(version,prefs.getString("head",null))
            assertEquals(prefs.getLong("total",-1),prefs.getLong("bytes",0))
            assertEquals(1,remote.data.keys.count { "/commits/" in it })
            remote.strongTags = false
            store.enqueue()
            waitDone()
            assertEquals(320000L,remote.mediaRead)
            assertEquals(160000L,remote.media)
            remote.strongTags = true
            store.enqueue()
            waitDone()
            // 强标签变化且长度相同、另一份原件丢失，都应补传，不能覆盖冲突对象。
            val second = remote.data.keys.single { "/media/" in it && it != first }
            remote.data[first] = ByteArray(80000)
            remote.data.remove(second)
            store.enqueue()
            waitDone()
            assertEquals(320000L,remote.media)
            assertTrue(remote.data.getValue(first).all { it == 0.toByte() })
            assertTrue(second in remote.data)
            val latest = Publication(app.cloudClient(account) {},"resume").history().latest!!
            assertFalse(latest.catalog.items.any { first.endsWith(it.members.single().path) })
        } finally {
            releases.forEach { it.countDown() }
            store.save(null)
            app.cloudFixture = null
        }
    }

    @Test fun slowPublishAllowsWritesAndMergesRequests() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        val db = app.database
        db.clearAllTables()
        val store = CloudStore(app)
        val remote = MemoryDav()
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        remote.beforeWrite = {
            entered.countDown()
            check(resume.await(15,java.util.concurrent.TimeUnit.SECONDS))
        }
        app.cloudFixture = remote
        val account = Account("https://example.invalid/dav/","fixture","synthetic")
        val config = Config(account,"queue",Scope(false,false,false),null,true,false,false)
        val prefs = store.prefs
        suspend fun waitUntil(predicate: () -> Boolean) {
            kotlinx.coroutines.withTimeout(30000) {
                while (!predicate()) {
                    check(!prefs.getBoolean("paused",false)) { prefs.getString("state","").orEmpty() }
                    kotlinx.coroutines.delay(100)
                }
            }
        }
        try {
            store.save(config)
            check(entered.await(20,java.util.concurrent.TimeUnit.SECONDS)) { prefs.getString("state","").orEmpty() }
            val path = "Download/bDouyin/videos/sample.mp4"
            val file = app.mediaRecovery.access.local(path)
            file.parentFile!!.mkdirs()
            file.writeBytes(InstrumentationRegistry.getInstrumentation().context.assets.open("recovery-one-second.mp4").use { it.readBytes() })
            db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId="test",userName="合成",downloadType="post",filePath=path))
            db.tagDao().insert(TagEntity(tagName="标签",id=1))
            assertTrue(app.databaseBackupCoordinator.backup().isFile)
            assertEquals(1L,prefs.getLong("request",0))
            assertTrue(app.videoTagRepository.setTagsAsUserEdit("test", listOf("标签")))
            waitUntil { prefs.getLong("request",0) > 1 }
            repeat(3) { store.onTagsChanged() }
            resume.countDown()
            waitUntil { prefs.getLong("done",-1) == prefs.getLong("request",0) }
            val publication = Publication(app.cloudClient(account) {},"queue")
            assertEquals(1,publication.history().versions.size)
            assertEquals(0L,remote.media)
            assertEquals(QuickBackup.QUEUED,store.backupChanges())
            waitUntil { prefs.getLong("done",-1) == prefs.getLong("request",0) }
            val versions = publication.history().versions
            assertEquals(2,versions.size)
            assertEquals("标签",versions.first().catalog.tags.single().name)
            store.pause()
            val previous = prefs.getLong("request",0)
            store.onTagsChanged()
            assertEquals(previous,prefs.getLong("request",0))
            CloudStore(app).enqueue()
            waitUntil { prefs.getLong("done",-1) > previous }
            assertEquals(3,publication.history().versions.size)
            assertEquals(file.length(),remote.media)
        } finally {
            resume.countDown()
            store.save(null)
            app.cloudFixture = null
        }
    }
}

class CloudGapTest {
    @Test fun missingLegacyFilesRequireExplicitApprovalAndAreScannedAgain() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RecoveryValidationApp
        check(app.packageName.endsWith(".recoveryvalidation"))
        app.database.clearAllTables()
        val dir = File(app.cacheDir,id()).apply { mkdirs() }
        val source = RecoveryMediaAccess(app,File(dir,"media"))
        val dao = app.database.downloadedVideoDao()
        val scope = Scope(true,false,false)
        val dav = MemoryDav()
        val pub = Publication(WebDav(Account("https://example.org/dav/","test","test"),
            OkHttpClient.Builder().addInterceptor(dav)),"demo")
        val key = RecoveryKey.generate()
        val video = "Download/bDouyin/videos/good.mp4"
        val missingVideo = "Download/bDouyin/videos/" + "影".repeat(85) + ".mp4"
        val first = "Download/bDouyin/images/legacy_01.webp"
        val second = "Download/bDouyin/images/legacy_02.webp"
        val third = "Download/bDouyin/images/legacy_03.webp"
        fun write(path: String) {
            val f = source.local(path)
            f.parentFile!!.mkdirs()
            f.writeText(path)
        }
        suspend fun scan() = CloudSnapshot(app,source).scan(File(dir,id()).apply { mkdirs() },"demo",
            scope,pub.history().latest?.catalog)
        try {
            write(video)
            write(third)
            for ((work,path) in listOf("good" to video,"image" to first,"bad" to missingVideo)) {
                dao.insert(DownloadedVideoEntity(awemeId=work,userName="合成",downloadType="like",filePath=path,
                    mediaType=if (work=="image") "image" else "video",coverPath=if (work=="image") first else ""))
            }
            val plan = scan()
            assertEquals(setOf("good"),plan.sources.keys)
            assertEquals(setOf("image","bad"),plan.gaps.map { it.work }.toSet())
            assertTrue(plan.gaps.any { it.reason.contains("首图") })
            assertTrue(plan.gaps.any { it.reason.contains("原视频") })
            val approved = plan.gaps.map { it.signature }.toSet()
            val history = pub.history()
            assertTrue(runCatching { pub.publish(plan,scope,null,history,dir,approvedGaps=approved) }
                .exceptionOrNull() is Problem)
            assertTrue(runCatching { pub.publish(plan,scope,key,history,dir) }.exceptionOrNull() is Problem)
            assertEquals(0L,dav.uploaded)
            val config = Config(Account("https://example.org/dav/","test","test"),"demo",scope,null,
                false,false,false,approvedGaps=approved)
            assertEquals(approved,json.fromJson(json.toJson(config),Config::class.java).approvedGaps)
            pub.publish(scan(),scope,key,history,dir,approvedGaps=approved)
            assertEquals(listOf("good"),pub.history().latest!!.catalog.items.map { it.id })
            assertEquals(3,dao.getAllAwemeIds().size)
            val restore = CloudRestore(app,RecoveryMediaAccess(app,File(dir,"out").apply { mkdirs() }))
            val prepared = restore.prepare(pub,pub.history().latest!!,true,key)
            assertEquals(2,prepared.missing)
            prepared.directory.deleteRecursively()
            write(first)
            val changed = scan()
            assertTrue(changed.gaps.any { it.reason.contains("第 2 张") })
            assertTrue(runCatching { changed.requireApproved(approved) }.exceptionOrNull() is Problem)
            write(second)
            val fixed = scan()
            fixed.requireApproved(approved)
            assertEquals(setOf("good","image"),fixed.sources.keys)
            assertEquals("bad",fixed.gaps.single().work)
            assertEquals(listOf(first,second,third,first),fixed.sources.getValue("image").map { it.original })
            assertEquals(first,dao.getByAwemeId("image")!!.filePath)
        } finally {
            dir.deleteRecursively()
        }
    }
}
