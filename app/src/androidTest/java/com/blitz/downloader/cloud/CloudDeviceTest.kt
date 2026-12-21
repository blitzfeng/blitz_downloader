package com.blitz.downloader.cloud

import android.app.Notification
import android.app.NotificationManager
import android.database.sqlite.SQLiteDatabase
import android.media.MediaMetadataRetriever
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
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

class CloudPanelTest {
    @get:Rule val compose = createAndroidComposeRule<CloudActivity>()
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
        compose.onNodeWithText("云备份已关闭").assertExists()
        compose.onNodeWithText("确认并开始备份").assertDoesNotExist()
        compose.onNodeWithText("测试读写连接").performScrollTo().performClick()
        compose.waitForIdle()
        assertFalse(CloudStore(compose.activity.application as RecoveryValidationApp).prefs.contains("generation"))
    }
}

class CloudConnectionTest {
    @get:Rule val compose = createAndroidComposeRule<CloudActivity>()

    @Test fun successfulTestPersistsOnlyCredentialsAndRefillsAfterReopen() {
        val app = compose.activity.application as RecoveryValidationApp
        val store = CloudStore(app)
        val remote = MemoryDav()
        val address = "https://example.invalid/dav/"
        remote.storage = true
        val name = "connection-fixture"
        val password = "test-only-password"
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
    @get:Rule val compose = createAndroidComposeRule<CloudActivity>()

    @Test fun localRecoveryIdAndPrivateScopesCanBePreviewedBeforeKeyConfirmation() = runBlocking<Unit> {
        val app = compose.activity.application as RecoveryValidationApp
        val store = CloudStore(app)
        val remote = MemoryDav()
        val db = app.database
        val path = "Download/bDouyin/videos/recovered.mp4"
        val work = localFileId(path)
        val video = app.mediaRecovery.access.local(path)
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
    override fun intercept(chain: Interceptor.Chain): Response {
        val r = chain.request()
        val path = r.url.encodedPath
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
                val entries = data.keys.filter { it.startsWith("$path/") }.joinToString("") { "<D:href>$it</D:href>" }
                body = ("<D:multistatus xmlns:D=\"DAV:\">" + entries + "</D:multistatus>").toByteArray()
                status = 207
            }
            else -> error("禁止改写历史")
        }
        if (r.method == "GET" && "/media/" in path) synchronized(this) { mediaRead += body.size }
        return Response.Builder().request(r).protocol(Protocol.HTTP_1_1).message("fixture").code(status)
            .apply {
                if (status == 204) header("Blitz-Checksum","1")
                if (status == 204 && storage) header("Blitz-Storage","1")
                if (status == 200) header("ETag",(if (strongTags) "" else "W/") + "\"" + body.contentHashCode() + "\"")
            }
            .header("Content-Length",body.size.toString()).body(body.toResponseBody()).build()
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
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.applicationContext as RecoveryValidationApp
    // 从合成版本另建旧格式网盘，旧版连 JPG 一起加密且完成标记没有 diagnosticImages。
    private fun legacyCopy(source: MemoryDav, version: Version, key: RecoveryKey, dir: File): Publication {
        val remote = MemoryDav()
        remote.data.putAll(source.data)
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
            if (it.encrypted) it else {
                plain.writeBytes(remote.data.getValue(prefix + it.ref.path))
                it.copy(ref = seal("versions/${c.versionId}/attachments/${id()}.enc"))
            }
        }
        plain.writeText(json.toJson(map.copy(attachments = entries)))
        val old = c.copy(restore = seal(restore.path),attachments = entries.map { it.ref },diagnosticImages = null)
        val marker = json.toJsonTree(old).asJsonObject.apply { remove("diagnosticImages") }
        remote.data[prefix + "commits/" + c.name] = marker.toString().toByteArray()
        return pub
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
            store.enqueue(false)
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
            pub.publish(scan(),scope,key,pub.history(),dir)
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
            SQLiteDatabase.openDatabase(wrong.path,null,SQLiteDatabase.OPEN_READWRITE).use { it.version = 44 }
            assertTrue(runCatching { wrong.verifyV43() }.exceptionOrNull() is Problem)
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
            val legacyPub = legacyCopy(memory,latest,key,dir)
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
            val info = prepared.database.verifyV43()
            assertEquals(3L,info.counts["downloaded_videos"])
            db.videoTagDao().deleteAllForVideo("v")
            restore.apply(prepared)
            assertEquals("existing",target.local(video).readText())
            assertTrue(DiagnosticStorage.archive(app).open(uuid,"v").issues.isEmpty())
            assertTrue(restore.rollback.verifyV43().counts["video_tags"] == 0L)
            val installed = app.getDatabasePath(AppDatabase.DB_NAME)
            installed.verifyV43()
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
        val history = pub.history()
        assertEquals(2,history.versions.size)
        val access = RecoveryMediaAccess(app,File(app.noBackupFilesDir,"receiver"))
        val restore = CloudRestore(app,access)
        assertNull(app.database.downloadedVideoDao().getByAwemeId("v"))
        restore.apply(restore.prepare(pub,history.latest!!,false,null))
        assertNull(app.database.downloadedVideoDao().getByAwemeId("v"))
        val plan = restore.prepare(pub,history.latest!!,true,key)
        assertEquals(0,plan.missing)
        restore.apply(plan)
        val installed = app.getDatabasePath(AppDatabase.DB_NAME)
        assertEquals(3L,installed.verifyV43().counts["downloaded_videos"])
        SQLiteDatabase.openDatabase(installed.path,null,SQLiteDatabase.OPEN_READONLY).use { sql ->
            val uuid = sql.rows("SELECT analysisUuid FROM video_ai_analysis") { getString(0) }.single()
            assertTrue(DiagnosticStorage.archive(app).open(uuid,"v").issues.isEmpty())
            assertEquals("旅行",sql.rows("SELECT tagName FROM video_tags") { getString(0) }.single())
            val input = sql.rows("SELECT inputsJson FROM media_recovery_record") {
                json.fromJson(getString(0),com.blitz.downloader.model.RecoveryInputs::class.java)
            }.single()
            assertEquals(listOf("set_01.jpg","set_01.mp4","set_02.jpg"),input.members.map { access.local(it).name })
            assertEquals(history.latest!!.catalog.items.single { it.id == "r" }.members.map { it.ref.digest },
                input.members.map { access.local(it).digest() })
            val path = sql.rows("SELECT filePath FROM downloaded_videos WHERE watched=1 AND exportCount=2") { getString(0) }.single()
            assertTrue(access.videoSize(path)!!.width > 0)
        }
        assertEquals(0L,memory.uploaded)
    }
}

class CloudShortcutTest {
    @get:Rule val compose = createEmptyComposeRule()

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
                compose.waitUntil(10000) { compose.onAllNodesWithText("云备份已关闭").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("关闭").performClick()
                store.save(Config(account, "shortcut", Scope(false,false,false), null, false, false, false))
                awaitDone(1)
                val before = store.prefs.getLong("request", 0)
                file.parentFile!!.mkdirs()
                file.writeBytes(instrument.context.assets.open("recovery-one-second.mp4").use { it.readBytes() })
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId="shortcut", userName="合成作者",
                    downloadType="post", filePath=path))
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
                compose.waitUntil(10000) { compose.onAllNodesWithText("暂停").fetchSemanticsNodes().isNotEmpty() }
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
            }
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
    @get:Rule val compose = createAndroidComposeRule<CloudActivity>()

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
            db.videoTagDao().insert(VideoTagEntity("test","标签"))
            assertTrue(app.databaseBackupCoordinator.backup().isFile)
            waitUntil { prefs.getLong("request",0) > 1 }
            repeat(3) { store.enqueue(false) }
            resume.countDown()
            waitUntil { prefs.getLong("done",-1) == prefs.getLong("request",0) }
            val publication = Publication(app.cloudClient(account) {},"queue")
            val versions = publication.history().versions
            assertEquals(2,versions.size)
            assertEquals("标签",versions.first().catalog.tags.single().name)
            store.pause()
            val previous = prefs.getLong("request",0)
            store.enqueue(false)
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
