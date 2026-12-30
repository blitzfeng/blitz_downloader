package com.blitzfeng.blitzwatch

import android.util.Base64
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.blitzfeng.blitzwatch.data.PlayCount
import com.blitzfeng.blitzwatch.data.SettingsRepository
import java.io.File
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException
import java.net.Proxy
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID

// 仅在显式给出本机回环端口和临时证书时运行。每个客户端各用一份真实、可重开的 Room。
internal class PlaylistLoopback {
    private val params = InstrumentationRegistry.getArguments()
    val site by lazy { parseSite("https://localhost:${params.getString("p72Port")}/files") }
    val client by lazy {
        val der = Base64.decode(params.getString("p72Cert"), Base64.DEFAULT)
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert).build()
        openListClient().newBuilder().proxy(Proxy.NO_PROXY)
            .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
    }

    fun control(path: String) = client.newCall(Request.Builder().url(site.resolve("/$path")!!).build())
        .execute().use {
            check(it.isSuccessful)
            com.google.gson.JsonParser.parseString(it.body!!.string()).asJsonObject
        }

    fun requireServer() = assumeTrue(params.containsKey("p72Port"))
}

internal class PlaylistSyncTest {
    private val endpoint = PlaylistLoopback()
    private val site get() = endpoint.site
    private val client get() = endpoint.client
    private fun control(path: String) = endpoint.control(path)

    private inner class Device(val fixture: LibraryFixture, val rev: HomeRevision, var who: String) {
        val db get() = fixture.db
        val id = rev.localId
        val repo = PlaylistRepository({ db }, rev, 1) { LibraryState(rev.scope, revision = rev, session = 1) }
        var drop = false
        var stopped = false
        var stale = false
        var afterWrite: (suspend () -> Unit)? = null
        var expireSessionAfterPage = false
        var writes = 0
        var invalidAfter: Long? = null
        var lastBody = ""
        val http = client.newBuilder().addInterceptor { chain ->
            val req = chain.request()
            if (stopped || req.url.queryParameter("after")?.toLong()?.let { it == invalidAfter } == true)
                throw IOException()
            if (req.method == "POST") {
                writes++
                lastBody = okio.Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            }
            val response = chain.proceed(req)
            if (expireSessionAfterPage && req.url.encodedPath.endsWith("/changes")) stale = true
            if (req.method == "POST") afterWrite?.let { callback ->
                afterWrite = null
                runBlocking { callback() }
            }
            if (drop && req.method == "POST") {
                response.close()
                drop = false
                throw IOException()
            }
            response
        }.build()

        suspend fun sync() {
            val api = PlaylistApi(http, Session(site, rev.scope.accountId, who), "demo")
            PlaylistSync(db, id, PlaylistSession(api) { it() }, { !stale }).run()
        }

        suspend fun reject(issue: SyncIssue) {
            val error = runCatching { sync() }.exceptionOrNull()
            assertEquals(issue, (error as? SyncFailure)?.issue)
        }

        suspend fun row(key: String) = db.playlists().find(id, key)!!
        suspend fun version(key: String) = row(key).revision
        suspend fun ids(key: String) = repo.members(key, version(key)).map { it.videoId }
        suspend fun watch(key: String, video: String, pass: Long): PlaybackPoint {
            val start = repo.start(VideoQuery(playlist = key), video)!!
            val round = Round(start.name, start.ids, start.ids, false, origin = start.origin)
            val asset = db.film(rev, video)!!.asset
            val point = PlaybackPoint(id, RECENT, round.key, round.source, false, video, asset.sha256,
                asset.size, round.ids.indexOf(video), round.ids.size, pass, pass * 4000, PlayIntent.PAUSED, 100, start.origin)
            db.saveViewing(point, round)
            return point.copy(purpose = start.origin.purpose)
        }
    }

    private fun scenario(block: suspend (Device, Device, String) -> Unit) = runBlocking {
        endpoint.requireServer()
        LibraryFixture().use { first ->
            LibraryFixture().use { second ->
                suspend fun device(f: LibraryFixture, who: String, account: Long) = Device(f,
                    f.apply(Sample(5), LibraryScope(site.toString(), account, "demo")).library.revision, who)
                block(device(first, "phone", 10), device(second, "car", 11), UUID.randomUUID().toString().take(8))
            }
        }
    }

    @Test fun carFirstUploadKeepsPendingAndDeviceTargetsSeparate() = runBlocking {
        endpoint.requireServer()
        val name = UUID.randomUUID().toString().take(8)
        LibraryFixture().use { first ->
            LibraryFixture().use { second ->
                val scope = LibraryScope(site.toString(), 10, "demo")
                // 两个独立 Room 库共用账号。测试身份 reader 只读访问同一服务空间。
                val car = Device(first, first.apply(Sample(5), scope).library.revision, "reader")
                val phone = Device(second, second.apply(Sample(5), scope).library.revision, "phone")
                val key = car.repo.create(name, listOf("02", "00"))
                val pending = car.db.playlists().pending(car.id).single()
                car.sync()
                assertEquals(0, car.writes)
                assertEquals(pending.operationId, car.db.playlists().pending(car.id).single().operationId)
                assertEquals(listOf("02", "00"), car.ids(key))
                car.who = "phone"
                car.sync()
                car.sync()
                assertEquals(1, car.writes)
                assertTrue(car.db.playlists().pending(car.id).isEmpty())
                control("checkpoint")
                phone.sync()
                assertEquals(car.ids(key), phone.ids(key))
                assertNull(phone.repo.quick("03"))
                val other = phone.repo.create("$name-手机", listOf("01"))
                phone.sync()
                car.sync()
                assertEquals(key, car.repo.quick("03")!!.list)
                assertEquals(other, phone.repo.quick("04")!!.list)
                car.sync()
                phone.sync()
                car.sync()
                assertEquals(listOf("02", "00", "03"), phone.ids(key))
                assertEquals(listOf("01", "04"), car.ids(other))
            }
        }
    }

    @Test fun earlierBackupKeepsPendingAndLocalState() = scenario { a, b, prefix ->
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "p83-$prefix")
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun preferences(name: String) = SettingsRepository(PreferenceDataStoreFactory.create(scope = owner) {
            File(root, "$name.preferences_pb")
        })
        try {
            val phone = preferences("phone")
            val car = preferences("car")
            phone.setPlayCount(PlayCount(2))
            car.setPlayCount(PlayCount(5))
            val key = a.repo.create(prefix, listOf("00", "02"))
            a.sync()
            b.sync()
            val left = a.watch(key, "00", 2)
            val right = b.watch(key, "02", 1)
            control("checkpoint")
            b.repo.rename(key, b.version(key), "$prefix-较新")
            b.sync()
            a.sync()
            assertEquals("$prefix-较新", a.row(key).name)
            val before = a.db.sync().position(a.id)!!
            val draft = a.repo.create("$prefix-待办", listOf("04"))
            val pending = a.db.playlists().pending(a.id).single()
            control("rollback")
            a.reject(SyncIssue.REVIEW)
            b.sync()
            val after = a.db.sync().position(a.id)!!
            assertNotEquals(before.generation, after.generation)
            assertEquals(before.cursor - 1, after.cursor)
            assertEquals(pending.operationId, a.db.playlists().pending(a.id).single().operationId)
            assertEquals(listOf("04"), a.ids(draft))
            for ((device, point) in listOf(a to left, b to right)) {
                assertEquals(prefix, device.row(key).name)
                assertEquals(point, device.db.viewing().point(device.id, point.purpose))
                assertEquals(point.videoId, device.db.viewing().history(device.id).first().single().videoId)
                val query = VideoQuery(author = "0", watched = Watched.SEEN).toggle("0")
                assertEquals(listOf(point.videoId), device.db.orderedIds(device.rev, query))
            }
            assertEquals(PlayCount(2), phone.settings.first().playCount)
            assertEquals(PlayCount(5), car.settings.first().playCount)
        } finally {
            owner.coroutineContext.job.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    @Test fun bothOrdersConverge() = scenario { phone, car, prefix ->
        for ((i, pair) in listOf(phone to car, car to phone).withIndex()) {
            val (one, two) = pair
            val abc = listOf("A", "B", "C")
            val all = abc + "D"
            val reorder = phone.repo.create("$prefix-$i-甲", abc)
            val swap = phone.repo.create("$prefix-$i-乙", all)
            val cross = phone.repo.create("$prefix-$i-丙", abc)
            val conflict = phone.repo.create("$prefix-$i-丁", abc)
            val deleted = phone.repo.create("$prefix-$i-戊", abc)
            val sort = phone.repo.create("$prefix-$i-己", abc)
            val rename = phone.repo.create("$prefix-$i-庚", abc)
            phone.sync()
            car.sync()
            phone.repo.save(reorder, phone.version(reorder), abc.reversed())
            car.repo.add(reorder, car.version(reorder), listOf("D"))
            phone.repo.save(swap, phone.version(swap), listOf("B","A","C","D"))
            car.repo.save(swap, car.version(swap), listOf("A","B","D","C"))
            phone.repo.save(cross, phone.version(cross), listOf("A","C"))
            car.repo.add(cross, car.version(cross), listOf("001"))
            phone.repo.add(cross, phone.version(cross), listOf("001"))
            phone.repo.rename(conflict, phone.version(conflict), "$prefix-$i-手机")
            car.repo.rename(conflict, car.version(conflict), "$prefix-$i-车机")
            phone.repo.delete(deleted, phone.version(deleted))
            car.repo.add(deleted, car.version(deleted), listOf("D"))
            phone.repo.save(sort, phone.version(sort), listOf("B","A","C"))
            car.repo.save(sort, car.version(sort), listOf("C","B","A"))
            phone.repo.rename(rename, phone.version(rename), "$prefix-$i-新")
            car.repo.add(rename, car.version(rename), listOf("D"))
            one.sync()
            two.sync()
            one.sync()
            two.sync()
            for (device in listOf(one, two)) {
                assertEquals("CBAD", device.ids(reorder).joinToString(""))
                assertEquals("BADC", device.ids(swap).joinToString(""))
                assertEquals(listOf("A","C","001"), device.ids(cross))
                assertEquals("$prefix-$i-新", device.row(rename).name)
                assertEquals(all, device.ids(rename))
                assertNull(device.row(deleted).activeName)
                for (key in listOf(conflict, deleted, sort)) {
                    val copy = device.repo.observe().first().single { it.conflictOf == key }
                    assertFalse(copy.autoOffline || copy.recent)
                }
                assertTrue(device.db.playlists().pending(device.id).isEmpty())
            }
        }
    }

    @Test fun failureReplayRecoveryAndIsolation() = scenario { a, b, prefix ->
        val key = a.repo.create(prefix, listOf("00","01","02","03"), true)
        a.drop = true
        a.reject(SyncIssue.NETWORK)
        val frozen = a.lastBody
        a.fixture.reopen()
        a.stopped = true
        a.reject(SyncIssue.NETWORK)
        a.stopped = false
        a.sync()
        assertEquals(frozen, a.lastBody)
        b.sync()
        val left = a.watch(key, "01", 2)
        val right = b.watch(key, "00", 1)
        b.repo.save(key, b.version(key), listOf("03","00"))
        b.sync()
        a.sync()
        assertEquals(left, a.db.viewing().point(a.id, left.purpose))
        assertEquals(right, b.db.viewing().point(b.id, right.purpose))
        assertEquals("01", a.db.viewing().last(a.id)?.videoId)
        assertEquals("00", b.db.viewing().last(b.id)?.videoId)
        assertEquals(1, a.db.viewing().watchedCount(a.id).first())
        assertEquals(1, b.db.viewing().watchedCount(b.id).first())
        assertEquals(listOf("00","01","02","03"), a.db.round(a.db.viewing().point(a.id)!!)!!.ids)
        val query = VideoQuery(playlist = key)
        assertEquals("03", a.repo.start(query, point = left)?.selected)
        b.repo.save(key, b.version(key), listOf("00"))
        b.sync()
        a.sync()
        assertNull(a.repo.start(query, point = left))
        assertTrue(a.row(key).autoOffline && a.row(key).recent)
        b.repo.delete(key, b.version(key))
        assertNull(b.repo.observe().first().single { it.playlistId == key }.deletedAt)
        control("advance")
        val deletionTime = control("advance").get("now").asLong
        b.drop = true
        b.reject(SyncIssue.NETWORK)
        control("advance")
        b.sync()
        val at = b.db.sync().confirmed(b.id, key)!!.deletedAt!!
        assertEquals(deletionTime, at)
        b.repo.restore(key, b.version(key), prefix)
        b.sync()
        a.repo.create("$prefix-离线", listOf("001"))
        control("restore")
        a.reject(SyncIssue.REVIEW)
        assertFalse(a.row(key).autoOffline || a.row(key).recent)
        assertEquals(1L, a.db.sync().confirmed(a.id, key)!!.deletionEpoch)
        val pending = a.db.playlists().pending(a.id).single()
        val writes = a.writes
        a.who = "other"
        a.reject(SyncIssue.SPACE)
        a.fixture.reopen()
        assertTrue(a.repo.observe().first().isEmpty())
        assertTrue(runCatching { a.repo.create("隔离") }.exceptionOrNull() is PlaylistConflict)
        a.who = "stranger"
        a.reject(SyncIssue.DENIED)
        a.who = "reader"
        a.sync()
        assertEquals(writes, a.writes)
        a.who = "phone"
        a.repo.preserve(pending.playlistId, a.version(pending.playlistId), "$prefix-保留")
        a.sync()
        assertEquals(writes + 1, a.writes)
        b.sync()
        b.repo.rename(key, b.version(key), "$prefix-远端")
        b.sync()
        val before = a.db.sync().position(a.id)
        a.expireSessionAfterPage = true
        assertTrue(runCatching { a.sync() }.exceptionOrNull() is ConnectionFailure)
        assertEquals(before, a.db.sync().position(a.id))
        assertEquals(prefix, a.row(key).name)
    }

    @Test fun offlineChainPageRollbackAndLargeList() = scenario { a, b, prefix ->
        val key = a.repo.create(prefix, listOf("001","02","00"))
        a.repo.add(key, 1, listOf("03"))
        a.repo.undo(a.repo.save(key, 2, listOf("03","00","02"))!!)
        a.repo.rename(key, 4, "$prefix-新")
        a.repo.delete(key, 5)
        a.repo.restore(key, 6, prefix)
        a.fixture.reopen()
        b.sync()
        val before = b.db.sync().position(b.id)!!.cursor
        a.sync()
        assertEquals(7, a.writes)
        val sql = b.db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER rollback_page BEFORE UPDATE ON SyncPosition BEGIN SELECT RAISE(ABORT,'test'); END")
        assertTrue(runCatching { b.sync() }.isFailure)
        assertNull(b.db.playlists().find(b.id, key))
        assertEquals(before, b.db.sync().position(b.id)!!.cursor)
        sql.execSQL("DROP TRIGGER rollback_page")
        b.invalidAfter = before + 4
        b.reject(SyncIssue.NETWORK)
        assertEquals(before + 4, b.db.sync().position(b.id)!!.cursor)
        b.fixture.reopen()
        b.invalidAfter = null
        b.sync()
        assertEquals(a.ids(key), b.ids(key))
        assertTrue("001" in b.ids(key))
        val many = List(10000) { "00$it" }
        val big = a.repo.create("$prefix-万条", many)
        a.sync()
        b.sync()
        assertEquals(many, b.ids(big))
        assertEquals(0, b.writes)
    }

    @Test fun collisionAndOldRelation() = scenario { a, b, prefix ->
        val key = a.repo.create(prefix, listOf("00"))
        val draft = b.repo.create(prefix, listOf("01"))
        a.sync()
        b.reject(SyncIssue.NAME)
        assertEquals(listOf("01"), b.ids(draft))
        assertEquals(listOf("00"), b.ids(key))
        val posts = b.writes
        b.reject(SyncIssue.NAME)
        assertEquals(posts, b.writes)
        b.repo.preserve(draft, b.version(draft), "$prefix-另存")
        b.sync()
        a.repo.save(key, a.version(key), emptyList())
        b.repo.save(key, b.version(key), emptyList())
        b.repo.add(key, b.version(key), listOf("00"))
        b.sync()
        a.sync()
        assertEquals(listOf("00"), a.ids(key))
    }

    @Test fun concurrentEditFrozenAndPurged() = scenario { a, b, prefix ->
        val key = a.repo.create(prefix, listOf("00"))
        a.afterWrite = { a.repo.add(key, a.version(key), listOf("01")) }
        a.drop = true
        a.reject(SyncIssue.NETWORK)
        assertEquals(2, a.db.playlists().pending(a.id).size)
        a.fixture.reopen()
        a.sync()
        b.sync()
        assertEquals(listOf("00", "01"), b.ids(key))
        assertEquals(3, a.writes)
        val list = a.row(key)
        a.repo.delete(key, list.revision)
        a.sync()
        b.sync()
        assertEquals(1L, a.row(key).epoch)
        val old = b.row(key)
        val api = PlaylistApi(b.http, Session(site, 11, "car"), "demo")
        val access = api.access()
        val restore = PendingEdit(operationId = UUID.randomUUID().toString(), playlistId = key, localId = b.id,
            kind = "restore", name = prefix, baseVersion = old.serverVersion)
        repeat(30) { control("advance") }
        val error = runCatching { api.post(access, restore, emptyList()) }.exceptionOrNull()
        assertEquals(SyncIssue.EXPIRED, (error as SyncFailure).issue)
        a.sync()
        assertNull(a.db.playlists().find(a.id, key))
        b.repo.restore(key, b.version(key), prefix)
        b.reject(SyncIssue.EXPIRED)
        assertNull(b.db.sync().confirmed(b.id, key))
        assertEquals(1, b.writes) // 只有上面显式发出的 410 探针
        assertNull(b.row(key).activeName)
        assertEquals(listOf("00", "01"), b.db.playlists().items(b.id, key).map { it.videoId })
        assertFalse(api.snapshot(api.access()).events.any { it.id == key })
    }

    @Test fun automaticSourcesAfterMissedCycle() = scenario { a, b, prefix ->
        val other = a.repo.create("$prefix-其他", listOf("01"), true)
        val key = a.repo.create(prefix, listOf("00", "01"), true)
        a.sync()
        b.sync()
        assertEquals(key, a.db.playlists().quickTarget(a.id)!!.playlistId)
        assertNull(b.db.playlists().quickTarget(b.id))
        a.db.offline().exclude(Exclusion(a.id, "00"))
        a.watch(key, "00", 1)
        b.repo.add(key, b.version(key), listOf("02"))
        b.sync()
        a.sync()
        assertEquals(setOf("01", "02"), a.db.offline().automatic(a.id).toSet())
        assertFalse(b.row(key).autoOffline)
        b.repo.delete(key, b.version(key))
        b.repo.restore(key, b.version(key), prefix)
        b.sync()
        // 仅应用同一代的完整快照，不消费删除和恢复增量。
        val api = PlaylistApi(a.http, Session(site, 10, "phone"), "demo")
        val access = api.access()
        val page = api.snapshot(access)
        a.db.withTransaction {
            SyncProjection(a.db, a.id).apply(access, page, true, a.db.sync().position(a.id))
        }
        assertFalse(a.row(key).autoOffline || a.row(key).recent)
        assertTrue(a.row(other).autoOffline)
        assertEquals(listOf("01"), a.db.offline().automatic(a.id))
        assertEquals(listOf("00"), a.db.offline().excluded(a.id))
        val old = a.db.viewing().point(a.id)!!
        a.db.saveViewing(old, a.db.round(old)!!)
        assertNull(a.repo.quick("03"))
    }

    @Test fun coordinatorCoalescesAndRetainsFailure() = scenario { a, _, prefix ->
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val state = MutableStateFlow(LibraryState(a.rev.scope, revision = a.rev, session = 1))
        val sessions = java.util.concurrent.atomic.AtomicInteger()
        val coordinator = SyncCoordinator(owner, { a.db }, state) { _, run ->
            sessions.incrementAndGet()
            run(PlaylistSession(PlaylistApi(a.http, Session(site, 10, "phone"), "demo")) { it() })
        }
        val history = a.db.sync().history(a.id)
        suspend fun waitFor(reason: String) = withTimeout(30000) { history.first { it.firstOrNull()?.reason == reason } }
        try {
            waitFor("启动")
            a.repo.create(prefix)
            waitFor("编辑")
            val success = a.db.sync().position(a.id)!!.success
            a.stopped = true
            repeat(10) { coordinator.trigger("立即同步") }
            waitFor("立即同步")
            assertEquals(success, a.db.sync().position(a.id)!!.success)
            assertEquals(SyncIssue.NETWORK, coordinator.state.value.issue)
            a.stopped = false
            coordinator.trigger("联网")
            waitFor("联网")
            delay(450)
            assertEquals(4, sessions.get())
            assertEquals(1, a.writes)
            assertNull(coordinator.state.value.issue)
        } finally {
            owner.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun badBaseAndMismatchedReceiptStayBlocked() = scenario { a, _, prefix ->
        val key = a.repo.create(prefix)
        a.sync()
        a.repo.rename(key, a.version(key), "$prefix-修改")
        val first = a.db.playlists().pending(a.id).single()
        a.db.sync().advance(first.operationId, 99999)
        a.reject(SyncIssue.REVIEW)
        assertEquals(1, a.writes)
        a.repo.preserve(key, a.version(key), "$prefix-保留")
        a.sync()
        a.repo.add(key, a.version(key), listOf("00"))
        a.drop = true
        a.reject(SyncIssue.NETWORK)
        val sent = a.db.playlists().pending(a.id).single()
        // 模拟异常旧库中的身份复用，生产逻辑不会改写已冻结行。
        a.db.openHelper.writableDatabase.execSQL("UPDATE sync_arguments SET videoId='01' WHERE operationId=?",
            arrayOf(sent.operationId))
        a.reject(SyncIssue.MISMATCH)
        val count = a.writes
        a.fixture.reopen()
        a.reject(SyncIssue.MISMATCH)
        assertEquals(count, a.writes)
        assertEquals(listOf("00"), a.ids(key))
    }

    @Test fun restoreNameCorrectionReplaysSameListAndKeepsTail() = scenario { a, b, prefix ->
        val ids = listOf("03", "001", "00")
        val key = a.repo.create(prefix, ids, true)
        a.sync()
        a.repo.delete(key, a.version(key))
        a.sync()
        b.sync()
        a.repo.restore(key, a.version(key), prefix)
        a.repo.add(key, a.version(key), listOf("04"))
        val other = b.repo.create(prefix)
        b.sync()
        a.reject(SyncIssue.NAME)
        val rejected = a.db.playlists().pending(a.id)
        val summary = a.repo.observe().first().single { it.playlistId == key }
        assertTrue(summary.renameRestore)
        assertTrue(runCatching { a.repo.correctRestore(key, summary.revision, prefix) }.isFailure)
        val renamed = "$prefix-恢复"
        a.repo.correctRestore(key, summary.revision, renamed)
        val fixed = a.db.playlists().pending(a.id)
        assertEquals(rejected.drop(1), fixed.drop(1))
        assertNotEquals(rejected.first().operationId, fixed.first().operationId)
        assertEquals(rejected.first().copy(operationId = fixed.first().operationId, name = renamed), fixed.first())
        a.fixture.reopen()
        a.drop = true
        a.reject(SyncIssue.NETWORK)
        val frozen = a.lastBody
        a.fixture.reopen()
        a.afterWrite = { assertEquals(frozen, a.lastBody) }
        a.sync()
        b.sync()
        for (d in listOf(a, b)) {
            assertEquals(renamed, d.row(key).name)
            assertEquals(ids + "04", d.ids(key))
            assertFalse(d.row(key).autoOffline)
            assertEquals(prefix, d.row(other).name)
            assertTrue(d.db.playlists().pending(d.id).isEmpty())
        }
    }

    @Test fun staleRestoreCorrectionCannotCrossDeletionCycle() = scenario { a, b, prefix ->
        val key = a.repo.create(prefix, listOf("01"))
        a.sync()
        a.repo.delete(key, a.version(key))
        a.sync()
        b.sync()
        a.repo.restore(key, a.version(key), prefix)
        b.repo.create(prefix)
        b.sync()
        a.reject(SyncIssue.NAME)
        val before = a.db.playlists().pending(a.id)
        b.repo.restore(key, b.version(key), "$prefix-另一端")
        b.repo.delete(key, b.version(key))
        b.sync()
        a.reject(SyncIssue.NAME)
        assertTrue(runCatching { a.repo.correctRestore(key, a.version(key), "$prefix-迟到") }.isFailure)
        assertFalse(a.repo.observe().first().single { it.playlistId == key }.renameRestore)
        assertEquals(before, a.db.playlists().pending(a.id))
    }

    @Test fun lateLocalDeleteKeepsExplicitChoicesButRemoteCycleResets() = scenario { a, b, prefix ->
        val key = a.repo.create(prefix, listOf("00", "01"), true)
        a.sync()
        a.watch(key, "00", 1)
        repeat(2) { index ->
            a.repo.delete(key, a.version(key))
            a.repo.restore(key, a.version(key), prefix)
            assertFalse(a.row(key).recent || a.row(key).autoOffline)
            assertNull(a.repo.quick("04"))
            a.repo.add(key, a.version(key), listOf("0${index + 2}"))
            a.repo.automatic(key, a.version(key), true)
            a.watch(key, "01", 2)
            if (index == 1) {
                a.drop = true
                a.reject(SyncIssue.NETWORK)
                a.fixture.reopen()
            }
            a.sync()
            assertTrue(a.row(key).recent && a.row(key).autoOffline)
            assertEquals(key, a.db.playlists().quickTarget(a.id)!!.playlistId)
            assertEquals(index + 1L, a.row(key).epoch)
        }
        b.sync()
        b.repo.delete(key, b.version(key))
        b.repo.restore(key, b.version(key), prefix)
        b.sync()
        a.sync()
        assertFalse(a.row(key).recent || a.row(key).autoOffline)
        assertNull(a.repo.quick("04"))
    }

    @Test fun realRebindRejectsOfflineDraftAndRestoresOriginalSources() = scenario { a, _, prefix ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = java.io.File(context.cacheDir, "p72-$prefix")
        val cache = com.blitzfeng.blitzwatch.playback.PlaybackCache(context, java.io.File(root, "cache"), { 50000000000L })
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val state = MutableStateFlow(LibraryState(a.rev.scope, revision = a.rev, session = 1))
        val access = Access(a.rev, 1)
        val dao = a.db.offline()
        val ready = CompletableDeferred<Unit>()
        val offline = OfflineRepository(owner, { a.db }, state, cache, java.io.File(root, "copies"), { false },
            { _, _ -> error("禁止取流") }, { ready.await() })
        try {
            val key = a.repo.create(prefix, listOf("00", "01"), true)
            a.sync()
            a.watch(key, "00", 1)
            val receipt = a.repo.quick("02")!!
            val assignment = a.repo.assignment("01")
            val source = offline.lists(access).single { it.playlistId == key }
            val draft = offline.preview(access, source).select(setOf("01"))
            val all = offline.preview(access, null)
            val assets = all.rows.associate { it.asset.videoId to it.asset }
            dao.exclude(Exclusion(a.id, "01"))
            dao.save(DownloadTask(assets.getValue("03"), true, status = DownloadStatus.PAUSED))
            ready.complete(Unit)
            withTimeout(10000) { offline.state.first { "00" in it.tasks } }
            val writes = a.writes
            control("rebind")
            a.reject(SyncIssue.SPACE)
            withTimeout(10000) { offline.state.first { it.tasks.keys == setOf("03") } }
            assertTrue(offline.lists(access).isEmpty())
            assertTrue(dao.automatic(a.id).isEmpty())
            assertFalse(dao.requested(a.id, "00"))
            assertTrue(dao.choices(a.id, key).isEmpty())
            assertTrue(a.db.orderedIds(a.rev, VideoQuery(playlist = key)).orEmpty().isEmpty())
            assertTrue(runCatching { offline.preview(access, source) }.isFailure)
            assertTrue(runCatching { offline.submit(draft) }.isFailure)
            assertTrue(runCatching { offline.automatic(access, listOf(source), emptySet()) }.isFailure)
            assertTrue(runCatching { a.repo.quick("04") }.isFailure)
            assertEquals(writes, a.writes)
            offline.submit(offline.preview(access, null).select(setOf("04")))
            assertTrue(dao.task(a.id, "04")!!.manual)
            assertEquals(DownloadStatus.PAUSED, dao.task(a.id, "03")!!.status)
            assertEquals(listOf("01"), dao.excluded(a.id))
            control("original")
            a.sync()
            assertTrue(dao.requested(a.id, "00"))
            assertTrue(offline.lists(access).any { it.playlistId == key && it.autoOffline })
            assertTrue(runCatching { offline.submit(draft) }.isFailure)
            assertTrue(runCatching { offline.automatic(access, listOf(source), emptySet()) }.isFailure)
            assertTrue(runCatching { a.repo.change(receipt) }.isFailure)
            assertTrue(runCatching { a.repo.assign(assignment, emptySet()) }.isFailure)
            assertEquals(listOf("01"), dao.excluded(a.id))
            assertTrue(dao.task(a.id, "04")!!.manual)
        } finally {
            control("original")
            owner.coroutineContext.job.cancelAndJoin()
            cache.release()
            root.deleteRecursively()
        }
    }
}
