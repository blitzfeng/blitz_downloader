package com.blitz.downloader.cloud

import android.content.SharedPreferences
import com.blitz.core.cloud.CloudV1
import kotlinx.coroutines.*
import okhttp3.Connection
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.*
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CloudUploadTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = Scope(false,false,false)
    private val base = "v1/demo/"
    private val files = ConcurrentHashMap<String,ByteArray>()
    private val puts = ConcurrentHashMap.newKeySet<String>()
    private val dirs = ConcurrentHashMap.newKeySet<String>()
    private val directoryRequests = AtomicInteger()
    private val queries = java.util.concurrent.ConcurrentLinkedQueue<List<String>>()
    private val fileRequests = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val paused = AtomicBoolean()
    private var corrupt = false
    private var offline = false
    private var storageReply: String? = null

    private fun plan(count: Int): Plan {
        val sources = (1..count).associate { i ->
            val bytes = "fixture-$i".toByteArray()
            val d = bytes.inputStream().transfer()
            val path = "media/${d.sha256.take(2)}/${d.sha256}.mp4"
            val m = Member(1,"video",path,d.size,d.sha256)
            "work$i" to listOf(Source("Download/bDouyin/videos/file$i.mp4",m,bytes::inputStream))
        }
        val items = sources.map { (id,src) ->
            Item(id,"author",emptyList(),"video",id,null,null,null,false,false,false,null,listOf(src.single().member),null)
        }
        return Plan(Catalog(1,"demo","test",listOf(Label("author","测试")),emptyList(),items),
            sources,null,emptyList(),emptyList(),emptyList())
    }

    // 回环网盘只接收合成数据。相同路径的第二次 PUT 会失败，摘要从收到的字节重新计算。
    private fun respond(r: RecordedRequest): MockResponse {
        val path = r.path!!.removePrefix("/dav/")
        if ("/media/" in path || "/attachments/" in path) fileRequests.add(path)
        val response = MockResponse()
        return when (r.method) {
            "HEAD" -> when {
                path == ".blitz-sha256-v1" && !offline -> {
                    if (r.getHeader("Authorization") != null) return response.setResponseCode(400)
                    if (storageReply != null) response.addHeader("Blitz-Storage", "1")
                    response.setResponseCode(204).addHeader("Blitz-Checksum","1")
                }
                files.containsKey(path) -> response.setHeader("Content-Length",files.getValue(path).size)
                else -> response.setResponseCode(404)
            }
            "POST" -> {
                if (offline) return response.setResponseCode(503)
                val body = r.body.readUtf8()
                if (body.startsWith("{")) {
                    assertEquals(".blitz-sha256-v1", path)
                    assertEquals(okhttp3.Credentials.basic("fixture","synthetic"), r.getHeader("Authorization"))
                    assertEquals(mapOf("op" to "storage", "library" to "demo"), json.fromJson(body, Map::class.java))
                    return response.setBody(checkNotNull(storageReply))
                }
                val paths = json.fromJson(body,Array<String>::class.java)
                queries.add(paths.toList())
                val rows = paths.map {
                    val d = files[it]?.inputStream()?.transfer()
                    val sha = if (corrupt && d != null) hash("wrong") else d?.sha256
                    mapOf("path" to it,"size" to (d?.size ?: -1L),"sha256" to sha)
                }
                response.setBody(json.toJson(rows))
            }
            "PUT" -> {
                if (r.getHeader("If-None-Match") != "*" || r.getHeader("Authorization") == null ||
                    !puts.add(path) || files.putIfAbsent(path,r.body.readByteArray()) != null)
                    response.setResponseCode(412)
                else response.setResponseCode(201)
            }
            "GET" -> files[path]?.let { response.setBody(okio.Buffer().write(it)) } ?: response.setResponseCode(404)
            "MKCOL" -> {
                directoryRequests.incrementAndGet()
                response.setResponseCode(if (dirs.add(path)) 201 else 405)
            }
            "PROPFIND" -> response.setBody(files.keys.filter { it.startsWith("$path/") }
                .joinToString("","<root>","</root>") { "<href>/dav/$it</href>" })
            else -> response.setResponseCode(405)
        }
    }

    private fun withServer(configure: OkHttpClient.Builder.() -> Unit = {}, home: HomeBackupRoot? = null,
                           test: suspend (WebDav) -> Unit) {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName(TEST_LOOPBACK).build()
        val server = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val client = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        MockWebServer().use { s ->
            s.useHttps(server.sslSocketFactory(),false)
            s.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = respond(request)
            }
            val address = s.startDav()
            val account = Account(home?.address(address.removeSuffix("dav/")) ?: address,"fixture","synthetic")
            val builder = OkHttpClient.Builder().sslSocketFactory(client.sslSocketFactory(),client.trustManager)
            builder.configure()
            runBlocking {
                withTimeout(30000) {
                    test(WebDav(account,builder,guard = { if (paused.get()) throw CancellationException() }, home = home != null))
                }
            }
        }
    }

    private suspend fun publish(dav: WebDav, plan: Plan, journal: TransferJournal? = null,
                                report: (PublishProgress) -> Unit = {}) =
        Publication(dav,"demo").publish(plan,scope,null,History(emptyList(),emptyList()),temp.root,
            journal = journal,progress = report)

    @Test fun dedicatedHomeDiscoveryRejectsFullDiskAndUnconfirmedCollection() {
        val requests = mutableListOf<String>()
        var child = ""
        fun folder(path: String) = """
            <D:response><D:href>/dav/$path</D:href><D:propstat>
            <D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop>
            <D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"""
        withServer({
            addInterceptor { chain ->
                val r = chain.request()
                val path = r.url.encodedPath
                requests += r.method + " " + path
                if (path != "/dav/") return@addInterceptor chain.proceed(r)
                val entries = if (child == "missing") "" else folder("") + child
                okhttp3.Response.Builder().request(r).code(207).message("Multi-Status")
                    .protocol(Protocol.HTTP_1_1)
                    .body("""<D:multistatus xmlns:D="DAV:">$entries</D:multistatus>""".toResponseBody()).build()
            }
        }) { dav ->
            fun discover(): List<String> {
                dav.checkHomeRoot()
                return BackupTarget.HOME.discover(dav)
            }
            assertTrue(discover().isEmpty())
            child = folder("v1/")
            files["v1/demo"] = ByteArray(0)
            assertEquals(listOf("demo"), discover())
            for (folder in listOf(folder("BlitzDownloader/"),folder("Media/"),folder("V1/"),"missing")) {
                child = folder
                assertThrows(Problem::class.java) { discover() }
            }
            assertEquals(2, requests.count { it == "PROPFIND /dav/v1" })
            assertTrue(requests.all { it == "PROPFIND /dav/" || it == "PROPFIND /dav/v1" })
            assertTrue(puts.isEmpty())
        }
    }

    @Test fun fullDiskChecksExistingFolderAndNeverWritesToTheDriveRoot() {
        val root = "/dav/BlitzDownloader/"
        val requests = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, String>>()
        var missing = true
        offline = true
        withServer({
            addInterceptor { chain ->
                val r = chain.request()
                val path = r.url.encodedPath
                requests.add(r.method to path)
                if (path != root) return@addInterceptor chain.proceed(r)
                val body = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>$root</D:href>
                    <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop>
                    <D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"""
                okhttp3.Response.Builder().request(r).code(if (missing) 404 else 207).message("Fixture")
                    .protocol(Protocol.HTTP_1_1).body(body.toResponseBody()).build()
            }
        }, home = HomeBackupRoot.FULL_DISK) { dav ->
            assertThrows(Problem::class.java) { dav.checkHomeRoot() }
            assertEquals(listOf("PROPFIND" to root), requests.toList())
            missing = false
            dav.checkHomeRoot()
            assertTrue(BackupTarget.HOME.discover(dav).isEmpty())
            assertTrue(requests.all { it.first == "PROPFIND" })
            assertThrows(Problem::class.java) { dav.probe() }
            val pub = Publication(dav, "demo")
            val commit = pub.publish(plan(1), scope, null, pub.history(), temp.root)
            assertEquals(commit, pub.history().latest!!.commit)
            assertTrue(puts.any { it.startsWith("BlitzDownloader/v1/demo/commits/") })
            assertTrue(requests.all { (_, path) -> path.startsWith(root) })
            assertTrue(requests.filter { it.first in setOf("PUT", "MKCOL") }.all { (_, path) ->
                path == root + "v1" || path.startsWith(root + "v1/")
            })
        }
    }

    @Test fun homeCancellationWithoutChecksumResumesByReadbackAndRechecksUnknownCommit() {
        offline = true
        val local = plan(1)
        val originals = local.unique.map { it.open().use { stream -> stream.transfer() } }
        val values = mutableMapOf<String,String>()
        val vps = mutableMapOf("head" to "vps-only")
        val log = journal(values)
        val writes = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val reads = java.util.concurrent.ConcurrentLinkedQueue<String>()
        withServer({
            addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when (req.method) {
                    "PUT" -> {
                        assertEquals("*", req.header("If-None-Match"))
                        assertTrue(path.startsWith("/dav/v1/demo/"))
                        writes.add(path)
                    }
                    "GET" -> reads.add(path)
                    "MKCOL" -> assertTrue(path == "/dav/v1" || path == "/dav/v1/demo" || path.startsWith("/dav/v1/demo/"))
                    else -> assertTrue(req.method in setOf("HEAD","PROPFIND"))
                }
                chain.proceed(req)
            }
        }) { dav ->
            val failure = runCatching {
                publish(dav,local,log) { if (it.files >= 1) paused.set(true) }
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertTrue(writes.isNotEmpty())
            assertFalse(files.keys.any { "/commits/" in it })
            paused.set(false)
            val pub = Publication(dav,"demo")
            val marker = pub.publish(local,scope,null,pub.history(),temp.root,journal = journal(values))
            assertEquals(writes.size, writes.distinct().size)
            assertTrue(writes.last().endsWith("/commits/" + marker.name))
            assertTrue(reads.containsAll(writes))
            val writeCount = writes.size
            pub.verifyInterruptedCommit(marker.versionId)
            val media = base + local.unique.first().member.path
            files.getValue(media)[0] = 0
            assertThrows(Problem::class.java) { pub.verifyInterruptedCommit(marker.versionId) }
            files.remove(media)
            assertThrows(Problem::class.java) { pub.verifyInterruptedCommit(marker.versionId) }
            assertEquals(writeCount, writes.size)
            assertEquals(originals,local.unique.map { it.open().use { stream -> stream.transfer() } })
            assertTrue(local.unique.all { journal(vps).media(it.member) == null })
            assertEquals(mapOf("head" to "vps-only"),vps)
        }
    }

    @Test fun homeCorruptReadbackCannotPublishAndRetryLeavesConflictingObjectUntouched() {
        offline = true
        val local = plan(1)
        val member = local.unique.single().member
        val media = base + member.path
        val damaged = ByteArray(member.size.toInt())
        val first = AtomicBoolean(true)
        withServer({
            addInterceptor { chain ->
                val request = chain.request()
                if (request.method == "GET" && request.url.encodedPath.endsWith(media) && first.getAndSet(false))
                    files[media] = damaged
                chain.proceed(request)
            }
        }) { dav ->
            assertTrue(runCatching { publish(dav,local) }.exceptionOrNull() is Problem)
            val pub = Publication(dav,"demo")
            assertNull(pub.history().latest)
            val commit = pub.publish(local,scope,null,pub.history(),temp.root)
            val saved = pub.loadVersion(commit).catalog.items.single().members.single()
            assertNotEquals(member.path,saved.path)
            assertArrayEquals(damaged,files.getValue(media))
            assertEquals(member.ref.digest,files.getValue(base + saved.path).inputStream().transfer())
        }
    }

    @Test fun productionReaderRejectsCoercedFieldsAndBrokenPrivateScope() {
        withServer { dav ->
            val publication = Publication(dav, "demo")
            val commit = publish(dav, plan(1))
            val name = base + "commits/" + commit.name
            val index = base + commit.catalog.path
            val original = files.getValue(name)
            val publicPart = CloudV1.readCommit("demo", commit.name, original)
            assertEquals(publication.loadVersion(commit).catalog, CloudV1.readCatalog(publicPart, files.getValue(index)))

            files[name] = json.toJson(commit.copy(scope = Scope(true, false, false))).toByteArray()
            assertEquals(publicPart, CloudV1.readCommit("demo", commit.name, files.getValue(name)))
            assertEquals(1, publication.restorePage().skipped)
            files[name] = json.toJsonTree(commit).asJsonObject.apply {
                addProperty("sequence", "1")
            }.toString().toByteArray()
            assertEquals(1, publication.restorePage().skipped)

            val data = com.google.gson.JsonParser.parseString(files.getValue(index).decodeToString()).asJsonObject
            data.getAsJsonArray("items")[0].asJsonObject.remove("liked")
            val damaged = data.toString().toByteArray()
            val digest = damaged.inputStream().transfer()
            files[index] = damaged
            files[name] = json.toJson(commit.copy(catalog = commit.catalog.copy(
                size = digest.size, sha256 = digest.sha256
            ))).toByteArray()
            assertEquals(0, publication.restorePage().skipped)
            assertEquals(1, publication.history().skipped)
        }
    }

    @Test fun notificationCountsInFlightBytesOnceAndWaitsForVerification() {
        val updates = mutableListOf<PublishProgress>()
        val meter = TransferMeter(100, 1, 20) { updates.add(it) }
        meter.emit("上传与校验中", true)
        assertEquals(20, updates.last().transferPercent(100))
        meter.sent(30)
        meter.emit(force = true)
        assertEquals(50, updates.last().transferPercent(100))
        assertEquals(1, updates.last().files)
        meter.verified(30)
        meter.finish(30)
        assertEquals(50, updates.last().transferPercent(100))
        assertEquals(2, updates.last().files)
        meter.sent(60)
        meter.emit(force = true)
        assertEquals(99, updates.last().transferPercent(100))
        assertNull(updates.last().transferPercent(0))
        meter.emit("发布前检查 1/3", true)
        assertNull(updates.last().transferPercent(100))
    }

    @Test fun storageIsOptionalAndIndependentOfChecksumState() {
        withServer { dav ->
            val statuses = mutableListOf<ChecksumStatus>()
            dav.onChecksumStatus = { statuses.add(it) }
            assertNull(dav.storage("demo"))
            val valid = """{"totalBytes":9000000000,"usedBytes":3000000000,"freeBytes":6000000000,"availableBytes":5999999999}"""
            storageReply = valid
            assertEquals(DiskSpace(9000000000,3000000000,6000000000,5999999999),dav.storage("demo"))
            for (bad in listOf("{}", "x".repeat(5000), valid.replace("5999999999", "6000000001"),
                    valid.replace("3000000000", "0"), valid.replace("9000000000", "-1"))) {
                storageReply = bad
                assertNull(dav.storage("demo"))
            }
            assertTrue(statuses.isEmpty())
            assertEquals(listOf(null), dav.hashes(listOf("v1/demo/commits/1-test.json")))
            assertEquals(listOf(ChecksumStatus()), statuses)
        }
    }

    @Test fun nextBatchStartsWhileSlowFileStillUploadingOnThreeHttp2Connections() {
        val plan = plan(35)
        val slow = plan.unique[31].member.path
        val next = plan.unique[32].member.path
        val slowStarted = CountDownLatch(1)
        val nextStarted = CountDownLatch(1)
        val three = CountDownLatch(3)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val connections = ConcurrentHashMap.newKeySet<Connection>()
        withServer({
            addNetworkInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                if (request.method != "PUT" || "/media/" !in path) return@addNetworkInterceptor chain.proceed(request)
                connections.add(checkNotNull(chain.connection()))
                val n = active.incrementAndGet()
                try {
                    peak.updateAndGet { maxOf(n,it) }
                    three.countDown()
                    check(three.await(5,TimeUnit.SECONDS))
                    if (path.endsWith(slow)) {
                        slowStarted.countDown()
                        check(nextStarted.await(5,TimeUnit.SECONDS))
                    }
                    if (path.endsWith(next)) {
                        check(slowStarted.await(5,TimeUnit.SECONDS))
                        nextStarted.countDown()
                    }
                    chain.proceed(request)
                } finally { active.decrementAndGet() }
            }
        }) { dav ->
            val progress = mutableListOf<PublishProgress>()
            publish(dav,plan) { progress.add(it) }
            assertEquals(3,peak.get())
            assertEquals(3,connections.size)
            assertTrue(connections.all { it.protocol() == Protocol.HTTP_2 })
            assertEquals(35,progress.last().files)
            assertEquals(plan.bytes,progress.last().bytes)
            assertEquals(plan.bytes,progress.last().sent)
            assertEquals(plan.catalog,Publication(dav,"demo").history().latest!!.catalog)
        }
    }

    @Test fun siblingDirectoriesCanBeCreatedTogetherAndSharedParentIsCreatedOnce() {
        val siblings = CountDownLatch(2)
        withServer({
            addNetworkInterceptor { chain ->
                val request = chain.request()
                if (request.method == "MKCOL" && request.url.encodedPath.contains("/media/")) {
                    siblings.countDown()
                    check(siblings.await(5,TimeUnit.SECONDS))
                }
                chain.proceed(request)
            }
        }) { dav ->
            val bytes = "fixture".toByteArray()
            val digest = bytes.inputStream().transfer()
            coroutineScope {
                listOf("aa/1","aa/2","bb/3").map {
                    async(Dispatchers.IO) { dav.upload("${base}media/$it",digest,bytes::inputStream,true) }
                }.awaitAll()
            }
            assertEquals(5,dirs.size)
            assertEquals(5,directoryRequests.get())
            assertEquals(3,puts.size)
        }
    }

    // 保留真实 TransferJournal 的序列化与旧键迁移路径，只替代 Android 的键值存储。
    private fun journal(values: MutableMap<String,String>): TransferJournal {
        val types = arrayOf(SharedPreferences::class.java,SharedPreferences.Editor::class.java)
        val prefs = Proxy.newProxyInstance(javaClass.classLoader,types) { proxy,method,args ->
            when (method.name) {
                "getAll" -> values.toMap()
                "edit" -> proxy
                "getString" -> values[args!![0]] ?: args[1]
                "putString" -> { values[args!![0] as String] = args[1] as String; proxy }
                "remove" -> { values.remove(args!![0]); proxy }
                else -> error(method.name)
            }
        } as SharedPreferences
        return TransferJournal(prefs) {}
    }

    @Test fun pauseAndRecreateKeepsOldAndNewCheckpointsWithoutDuplicatePuts() {
        val plan = plan(40)
        val values = mutableMapOf<String,String>()
        val first = plan.unique.first()
        val second = plan.unique[1]
        values["verified:" + first.member.sha256] = json.toJson(first.member.ref)
        values[second.member.path] = json.toJson(Checkpoint(second.member.ref,null))
        for (src in listOf(first,second)) files[base + src.member.path] = src.open().readBytes()
        withServer { dav ->
            val failure = runCatching {
                publish(dav,plan,journal(values)) { if (it.files >= 6) paused.set(true) }
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertFalse(files.keys.any { "/commits/" in it })
        }
        val restored = journal(values)
        val saved = plan.unique.count { restored.media(it.member) != null }
        assertTrue(saved in 6 until plan.count)
        val alreadyUploaded = puts.size
        paused.set(false)
        withServer { dav ->
            val progress = mutableListOf<PublishProgress>()
            publish(dav,plan,restored) { progress.add(it) }
            assertEquals(saved,progress.first().files)
            assertEquals(plan.count,progress.last().files)
            assertEquals(plan.bytes,progress.last().bytes)
            assertEquals(plan.count - 2 - alreadyUploaded,progress.last().uploaded)
            assertEquals(1,files.keys.count { "/commits/" in it })
        }
    }

    @Test fun homePreviewAndIncrementalPublishUseOnlyCurrentLibraryAndSkipOldMedia() {
        offline = true
        withServer(home = HomeBackupRoot.DEDICATED) { dav ->
            val pub = Publication(dav,"demo")
            val old = plan(2)
            val first = pub.publish(old,scope,null,pub.history(),temp.root)
            val saved = puts.toSet()
            fileRequests.clear()
            queries.clear()
            val reconnect = Publication(dav,"demo")
            assertEquals(first,reconnect.latestMarker())
            val history = reconnect.history(latestOnly = true).also { it.writable() }
            val next = plan(3).let { it.copy(catalog = it.catalog.copy(versionId = "next")) }
            val added = next.sources.getValue("work3").single().member
            assertEquals(MediaEstimate(2,old.bytes,1,added.size),next.mediaEstimate(history.latest))
            assertEquals(MediaEstimate(2,old.bytes,0,0),old.mediaEstimate(history.latest))
            assertEquals(MediaEstimate(0,0,3,next.bytes),next.mediaEstimate(null))
            assertEquals(saved,puts)
            assertTrue(fileRequests.isEmpty())
            reconnect.publish(next,scope,null,history,temp.root,incremental = true)
            assertEquals(1,reconnect.transferCount)
            // 首次写入新摘要前还会创建它的分片目录。
            assertEquals(setOf(base + added.path),fileRequests.filterNot { it == base + added.path.substringBeforeLast('/') }.toSet())
            assertEquals(setOf(base + added.path),(puts - saved).filter { "/media/" in it }.toSet())
            assertTrue(queries.isEmpty())
        }
    }

    @Test fun incrementalChecksOnlyNewAndReplacedFilesAndExplicitAuditFindsDamage() {
        withServer { dav ->
            val pub = Publication(dav,"demo")
            val first = plan(2)
            pub.publish(first,scope,null,pub.history(),temp.root)
            val normal = plan(3)
            val replacement = plan(4).sources.getValue("work4")
            val next = normal.copy(catalog = normal.catalog.copy(versionId="next",items=normal.catalog.items.map {
                if (it.id == "work2") it.copy(members = listOf(replacement.single().member)) else it
            }),sources = normal.sources + ("work2" to replacement))
            val reused = base + next.sources.getValue("work1").single().member.path
            val changed = setOf("work2","work3").map { base + next.sources.getValue(it).single().member.path }.toSet()
            files.getValue(reused)[0] = 0
            queries.clear()
            fileRequests.clear()
            pub.publish(next,scope,null,pub.history(),temp.root,incremental=true)
            assertEquals(2,pub.transferCount)
            assertEquals(changed,queries.flatten().filter { "/media/" in it }.toSet())
            assertFalse(reused in fileRequests)
            files.remove(changed.first())
            val saved = puts.toSet()
            fileRequests.clear()
            val checks = mutableListOf<Int>()
            val audit = pub.checkIntegrity("next",false) { n,_ -> checks += n }
            assertEquals(4,audit.total)
            assertEquals(1,audit.missing)
            assertEquals(1,audit.damaged)
            assertEquals(listOf(0,4),checks)
            assertTrue(fileRequests.isEmpty())
            assertThrows(Problem::class.java) { pub.checkIntegrity("test",false) }
            offline = true
            assertThrows(Problem::class.java) { pub.checkIntegrity("next",false) }
            assertTrue(fileRequests.isEmpty())
            assertEquals(audit,pub.checkIntegrity("next",true))
            assertEquals(changed + reused,fileRequests.toSet())
            assertEquals(saved,puts.toSet())
        }
    }

    @Test fun mismatchedServerDigestStopsPublication() {
        corrupt = true
        withServer { dav ->
            val failure = runCatching { publish(dav,plan(35)) }.exceptionOrNull()
            assertTrue(failure is Problem && "校验失败" in failure.reason)
            assertFalse(files.keys.any { "/commits/" in it })
        }
    }

    @Test fun missingChecksumEndpointStillVerifiesAcrossBatches() {
        offline = true
        val reads = AtomicInteger()
        withServer({
            addNetworkInterceptor { chain ->
                if (chain.request().method == "GET" && "/media/" in chain.request().url.encodedPath) reads.incrementAndGet()
                chain.proceed(chain.request())
            }
        }) { dav ->
            publish(dav,plan(34))
            assertEquals(34,reads.get())
        }
    }
    private fun diagnostic(bytes: ByteArray, image: Boolean = false): Diagnostic {
        val file = temp.newFile().apply { writeBytes(bytes) }
        val d = file.digest()
        return Diagnostic(id(),"work1",if (image) "images/${d.sha256}.jpg" else "snapshot.json",file,d)
    }

    @Test fun restorePagesLeaveOlderVersionsReachableAfterBrokenMarkers() {
        withServer { dav ->
            val pub = Publication(dav,"demo")
            val first = pub.publish(plan(1),scope,null,pub.history(),temp.root)
            for (sequence in 2..(RESTORE_PAGE_SIZE+1)) {
                files[base+"commits/$sequence-incomplete.json"] = "{".toByteArray()
            }
            val page = pub.restorePage()
            assertTrue(page.markers.isEmpty())
            assertEquals(RESTORE_PAGE_SIZE,page.skipped)
            val older = pub.restorePage(page.names,page.next)
            assertEquals(older.names.size,older.next)
            assertEquals(first,pub.loadVersion(older.markers.single()).commit)
        }
    }

    @Test fun dailyTagDeltaIsBoundToOneFullBackupAndItsKey() {
        val config = Scope(true,false,false)
        val full = plan(1).copy(database=temp.newFile().apply { writeBytes(ByteArray(131072) { 7 }) })
        val key = RecoveryKey.generate()
        withServer { dav ->
            val pub = Publication(dav,"demo")
            val c = pub.publish(full,config,key,pub.history(),temp.root)
            val zone = java.util.TimeZone.getTimeZone("GMT+08:00")
            val midnight = startOfDay(c.completedAt,zone)
            assertTrue(c.useTagDelta(midnight+86_399_999L,zone))
            assertFalse(c.useTagDelta(midnight+86_400_000L,zone))
            assertFalse(c.copy(scope=scope,database=null).useTagDelta(c.completedAt))
            val catalog = full.catalog.copy(versionId="labels",tags=listOf(Label("t1","新标签")),
                items=full.catalog.items.map { it.copy(tagKeys=listOf("t1")) })
            val payload = TagPatch(1,listOf(com.blitz.downloader.data.db.TagEntity(tagName="新标签",id=1)),
                emptyList(),mapOf("work1" to WorkTags(listOf("新标签"),1)))
            val patch = temp.newFile().apply { writeText(json.toJson(payload)) }
            val change = Plan(catalog,emptyMap(),patch,emptyList(),emptyList(),emptyList(),
                tagsOnly=true,tagBase=c.fullBase())
            fileRequests.clear()
            queries.clear()
            val delta = pub.publish(change,config,key,pub.history(),temp.root,incremental=true)
            val marker = CloudV1.readCommit("demo", delta.name, files.getValue(base + "commits/" + delta.name))
            assertEquals(catalog, CloudV1.readCatalog(marker, files.getValue(base + marker.catalog.path)))
            assertTrue(delta.database!!.size < c.database!!.size)
            assertTrue(fileRequests.isEmpty())
            assertFalse(queries.flatten().any { it.contains("/media/") || it.contains("/versions/test/") })
            val originalIndex = files.remove(base + c.catalog.path)!!
            val page = pub.restorePage()
            assertEquals(listOf(delta,c),page.markers)
            assertEquals(0,page.skipped)
            val latest = pub.loadVersion(page.markers.first())
            assertThrows(Problem::class.java) { pub.loadVersion(c) }
            files[base + c.catalog.path] = originalIndex
            assertEquals(payload,pub.tagInput(latest,key,temp.root).previous)
            val link = delta.tagBase!!
            assertEquals(c.fullBase(),link)
            assertThrows(IllegalArgumentException::class.java) { delta.copy(tagBase=link.copy(sequence=2)).check() }
            assertThrows(IllegalArgumentException::class.java) { delta.copy(tagBase=link.copy(database=delta.database)).check() }
            assertThrows(Problem::class.java) { link.verify(c.copy(libraryId="other"),delta) }
            assertThrows(Problem::class.java) { link.verify(c.copy(keyId="other"),delta) }
            assertThrows(Problem::class.java) { pub.tagInput(latest,RecoveryKey.generate(),temp.root) }
            assertEquals(0,pub.checkIntegrity("labels",false).missing)
            files.remove(base + c.database.path)
            assertEquals(1,pub.checkIntegrity("labels",false).missing)
        }
    }

    @Test fun imagesSharedAcrossVersionsAndAnalysesButTextRemainsSealed() {
        val jpg = byteArrayOf(-1,-40,-1,-32,1,2,3,-1,-39)
        val photo = diagnostic(jpg,true)
        val text = diagnostic("private-answer".toByteArray())
        val db = temp.newFile().apply { writeText("private-database") }
        val first = plan(1).copy(database = db,diagnostics = listOf(photo,text,diagnostic(jpg,true)))
        val key = RecoveryKey.generate()
        val scope = Scope(true,true,false)
        withServer { dav ->
            val pub = Publication(dav,"demo")
            val c = pub.publish(first,scope,key,pub.history(),temp.root)
            val ref = c.diagnosticImages!!.distinct().single()
            assertEquals(2,c.diagnosticImages.size)
            assertArrayEquals(jpg,files.getValue(base + ref.path))
            assertFalse(files.getValue(base + c.catalog.path).decodeToString().contains(ref.sha256))
            fun decrypt(r: Ref): ByteArray {
                val raw = temp.newFile().apply { writeBytes(files.getValue(base + r.path)) }
                val out = temp.newFile()
                key.decrypt(raw,out,base + r.path)
                return out.readBytes()
            }
            assertArrayEquals(db.readBytes(),decrypt(c.database!!))
            assertArrayEquals(text.file.readBytes(),decrypt(c.attachments.single()))
            val map = json.fromJson(decrypt(c.restore!!).decodeToString(),RestoreMap::class.java)
            map.check(c,first.catalog)
            assertEquals(listOf(false,true,false),map.attachments.map { it.encrypted })
            val bad = map.attachments.first().copy(file = "snapshot.json")
            assertThrows(IllegalArgumentException::class.java) {
                map.copy(attachments = listOf(bad) + map.attachments.drop(1)).check(c,first.catalog)
            }
            assertThrows(IllegalArgumentException::class.java) {
                c.copy(diagnosticImages = listOf(ref.copy(path = "../escape.jpg"))).check()
            }
            val extra = diagnostic(jpg + 7,true)
            val second = first.copy(catalog = first.catalog.copy(versionId = "second"),diagnostics = first.diagnostics + extra)
            var progress: PublishProgress? = null
            val next = pub.publish(second,scope,key,pub.history(),temp.root) { progress = it }
            assertEquals(ref,next.diagnosticImages!!.first())
            assertEquals(3,puts.count { "/media/" in it })
            assertEquals(second.bytes,progress!!.bytes)
            assertEquals(second.count,progress!!.files)
            assertEquals(2,pub.history().versions.size)
            assertArrayEquals(text.file.readBytes(),decrypt(c.attachments.single()))
            val labels = listOf(Label("t1","收藏"))
            val tagged = second.catalog.copy(versionId="tags",tags=labels,
                items=second.catalog.items.map { it.copy(tagKeys=listOf("t1")) })
            val tags = Plan(tagged,emptyMap(),db,emptyList(),emptyList(),emptyList(),tagsOnly=true)
            queries.clear()
            fileRequests.clear()
            val commit = pub.publish(tags,scope,key,pub.history(),temp.root,incremental=true)
            assertEquals(next.attachments,commit.inheritedAttachments)
            assertEquals(next.diagnosticImages,commit.diagnosticImages)
            assertTrue(commit.attachments.isEmpty())
            val restored = json.fromJson(decrypt(commit.restore!!).decodeToString(),RestoreMap::class.java)
            restored.check(commit,tagged)
            assertEquals(map.mappings,restored.mappings)
            assertArrayEquals(text.file.readBytes(),decrypt(restored.attachments.single { it.encrypted }.ref))
            assertArrayEquals(db.readBytes(),decrypt(commit.database!!))
            assertTrue(fileRequests.isEmpty())
            assertFalse(queries.flatten().any { "/media/" in it || "/attachments/" in it })
            assertEquals(0,pub.checkIntegrity("tags",false).damaged)
            queries.clear()
            val again = second.copy(catalog=tagged.copy(versionId="again"))
            val last = pub.publish(again,scope,key,pub.history(),temp.root,incremental=true)
            assertEquals(next.attachments,last.inheritedAttachments)
            assertTrue(fileRequests.isEmpty())
            assertFalse(queries.flatten().any { "/media/" in it || "/attachments/" in it })
        }
    }

    @Test fun resumeBatchesEncryptedFilesAndChecksCompletedObjectsOnlyAtPublication() {
        val plan = plan(35).copy(diagnostics = List(72) { diagnostic("answer-$it".toByteArray()) })
        val key = RecoveryKey.generate()
        val scope = Scope(false,true,false)
        val log = journal(ConcurrentHashMap())
        withServer { dav ->
            val pub = Publication(dav,"demo")
            val history = pub.history()
            val interrupted = runCatching {
                pub.publish(plan,scope,key,history,temp.root,journal = log) {
                    if (it.files >= 35+36) paused.set(true)
                }
            }
            assertTrue(interrupted.exceptionOrNull() is CancellationException)
            assertTrue(queries.any { it.size == 32 && it.all { p -> "/attachments/" in p } })
            val verified = (0 until 72).mapNotNull { log.privateFile("attachment-$it") }
                .filter { it.verified }.map { base + it.ref.path }
            assertTrue(verified.size in 36 until 72)
            val already = puts.toSet()
            queries.clear()
            paused.set(false)
            val c = pub.publish(plan,scope,key,history,temp.root,journal = log)
            assertEquals(72,c.attachments.size)
            assertEquals(72,puts.count { "/attachments/" in it })
            val rechecks = queries.flatten().groupingBy { it }.eachCount()
            for (path in verified + already.filter { "/media/" in it }) assertEquals(1,rechecks[path])
            assertTrue(queries.all { it.size in 1..32 })
            assertTrue(queries.any { row -> row.count { it in verified } > 1 })
        }
    }

    @Test fun deferredImageRemovedFromServerCannotBePublishedAndWillBeRepaired() {
        val plan = plan(1).copy(diagnostics = listOf(diagnostic(byteArrayOf(-1,-40,-1,1),true),diagnostic("answer".toByteArray())))
        val scope = Scope(false,true,false)
        val key = RecoveryKey.generate()
        val log = journal(ConcurrentHashMap())
        withServer { dav ->
            val pub = Publication(dav,"demo")
            val history = pub.history()
            val stopped = runCatching {
                pub.publish(plan,scope,key,history,temp.root,journal = log) { if (it.files == plan.count) paused.set(true) }
            }
            assertTrue(stopped.exceptionOrNull() is CancellationException)
            paused.set(false)
            val path = base + plan.diagnostics.first().image!!.path
            files.remove(path)
            puts.remove(path)
            assertTrue(runCatching { pub.publish(plan,scope,key,history,temp.root,journal = log) }.isFailure)
            assertNull(pub.history().latest)
            assertNull(log.privateFile("catalog"))
            pub.publish(plan,scope,key,history,temp.root,journal = log)
            assertArrayEquals(plan.diagnostics.first().file.readBytes(),files.getValue(path))
        }
    }
    @Test fun replacedImageIsRejectedBeforeOpeningUploadStream() {
        val photo = diagnostic(byteArrayOf(-1,-40,-1,7),true)
        photo.file.writeText("text")
        assertThrows(Problem::class.java) { photo.openImage() }
    }

    @Test fun fallbackAfterResumeReadsDeferredObjectsAndDetectsSameSizeDamage() {
        val plan = plan(1).copy(diagnostics = listOf(diagnostic("secret".toByteArray())))
        val scope = Scope(false,true,false)
        val log = journal(ConcurrentHashMap())
        val key = RecoveryKey.generate()
        withServer { dav ->
            val pub = Publication(dav,"demo")
            val history = pub.history()
            assertTrue(runCatching {
                pub.publish(plan,scope,key,history,temp.root,journal = log) { if (it.files == plan.count) paused.set(true) }
            }.exceptionOrNull() is CancellationException)
            paused.set(false)
            val path = base + log.privateFile("attachment-0")!!.ref.path
            val bytes = files.getValue(path)
            files[path] = ByteArray(bytes.size)
            val failure = runCatching {
                pub.publish(plan,scope,key,history,temp.root,journal = log) {
                    if (it.state.startsWith("发布前检查")) offline = true
                }
            }
            assertTrue(failure.isFailure)
            assertNull(pub.history().latest)
        }
    }
}
