package com.blitzfeng.blitzwatch

import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.data.library.DownloadStatus.*
import com.blitzfeng.blitzwatch.playback.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

internal class OfflineManagementTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private class Environment(val fixture: LibraryFixture, val access: Access, val repo: OfflineRepository,
        val state: MutableStateFlow<LibraryState>, val cache: PlaybackCache, val root: File, val ready: CompletableDeferred<Unit>) {
        val id = access.id
        val db = fixture.db
        val dao = db.offline()
        val lists = PlaylistRepository({ db }, access.revision, 1) { state.value }
    }

    private fun scenario(count: Int, block: suspend Environment.() -> Unit) = runBlocking {
        val root = File(context.cacheDir, "p62-${UUID.randomUUID()}")
        val cache = PlaybackCache(context, File(root, "cache"), { 50 * GB })
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        LibraryFixture().use { f ->
            try {
                val access = Access(f.apply(Sample(count, cover = false)).library.revision, 1)
                val state = MutableStateFlow(LibraryState(demo, revision = access.revision, session = 1))
                val ready = CompletableDeferred<Unit>()
                val files = File(root, "copies")
                val repo = OfflineRepository(owner, { f.db }, state, cache, files, { false },
                    { _, _ -> error("禁止取流") }, { ready.await() })
                Environment(f, access, repo, state, cache, files, ready).block()
            } finally {
                owner.coroutineContext.job.cancelAndJoin()
                cache.release()
                root.deleteRecursively()
            }
        }
    }

    @Test fun tenThousandAndStaleSelections() = scenario(10000) {
        val all = repo.preview(access, null)
        assertEquals(10000, all.rows.size)
        assertEquals(10240000L, all.bytes)
        assertTrue(dao.tasks(id).isEmpty())
        assertTrue(runCatching { repo.submit(all.select(emptySet())) }.isFailure)
        val list = lists.create("跨页", listOf("00", "01", "01", "09999", "不存在"))
        val source = db.playlists().find(id, list)!!
        val preview = repo.preview(access, source)
        assertEquals(3, preview.rows.size)
        lists.save(list, source.revision, listOf("00"))
        assertTrue(runCatching { repo.submit(preview) }.isFailure)
        dao.exclude(Exclusion(id, "00"))
        val assets = all.rows.associate { it.asset.videoId to it.asset }
        dao.publish(OfflineFile(assets.getValue("01"), "copy", "快照", "作者", null))
        dao.save(DownloadTask(assets.getValue("02"), true, status = PAUSED))
        assertTrue(runCatching { repo.submit(all) }.isFailure)
        assertEquals(listOf("00"), dao.excluded(id))
        val latest = repo.preview(access, null)
        assertEquals(9998, latest.rows.size)
        state.value = LibraryState(session = 2)
        assertTrue(runCatching { repo.submit(latest) }.isFailure)
        state.value = LibraryState(demo, revision = access.revision, session = 1)
        repo.submit(latest)
        assertTrue(runCatching { repo.submit(latest) }.isFailure)
        assertEquals(9999, dao.tasks(id).size)
        assertTrue(dao.excluded(id).isEmpty())
        assertTrue(repo.preview(access, null).rows.isEmpty())
    }

    @Test fun statusesAutomaticAndQuotaAtStartup() = scenario(8) {
        val rows = dao.assets(id).zip(listOf(FAILED, PAUSED, SPACE, WAITING, RUNNING, QUEUED)).map { (asset, status) ->
            DownloadTask(asset, true, status = status)
        }
        dao.enqueue(rows)
        repo.control(access, rows, TaskAction.RETRY)
        assertEquals(rows.map { if (it.status == FAILED) it.copy(status = QUEUED) else it }.toSet(), dao.tasks(id).toSet())
        repo.control(access, dao.tasks(id), TaskAction.PAUSE)
        assertTrue(dao.tasks(id).all { it.status == PAUSED || it.status == SPACE })
        repo.control(access, dao.tasks(id), TaskAction.RESUME)
        assertTrue(dao.tasks(id).all { it.status == QUEUED })
        repo.control(access, dao.tasks(id), TaskAction.CANCEL)
        assertTrue(dao.tasks(id).isEmpty())
        val a = lists.create("甲", listOf("00", "01"))
        val b = lists.create("乙", listOf("00"))
        dao.exclude(Exclusion(id, "01"))
        val before = db.playlists().pending(id)
        val draft = repo.lists(access)
        repo.automatic(access, draft, setOf(a, b))
        assertEquals(before, db.playlists().pending(id))
        assertEquals(listOf("00"), dao.automatic(id))
        assertTrue(runCatching { repo.automatic(access, draft, setOf(a)) }.isFailure)
        val other = File(root, "other/old.mp4")
        other.parentFile!!.mkdirs()
        other.writeBytes(ByteArray(1024))
        assertEquals(1024L, repo.usage().complete)
        val job = SupervisorJob()
        val preferences = File(root, "local.preferences_pb")
        val store = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(
            scope = CoroutineScope(job + Dispatchers.IO), produceFile = { preferences })
        val settings = com.blitzfeng.blitzwatch.data.SettingsRepository(store)
        try {
            settings.setQuota(1024)
            assertTrue(repo.state.value.tasks.isEmpty())
            repo.adjustQuota(settings.settings.first().offlineQuota!!)
        } finally { job.cancelAndJoin() }
        ready.complete(Unit)
        withTimeout(5000) { repo.state.first { it.tasks["00"]?.status == SPACE } }
        assertTrue(other.exists())
        assertEquals(0L, repo.state.value.completeBytes)
        assertNull(PlaybackCache(context, File(root, "error"), { error("不可读") }).let {
            try { it.space().available } finally { it.release() }
        })
    }

    @Test fun offlineRoundReopensAndAnotherLibraryCannotAffectAge() = scenario(3) {
        val other = fixture.apply(Sample(1), demo.copy(accountId = 8)).library.localId
        val ids = listOf("00", "01", "02")
        val round = Round(OFFLINE_SOURCE, ids, ids.reversed(), true)
        val asset = db.film(access.revision, "01")!!.asset
        val point = PlaybackPoint(id, RECENT, round.key, round.source, true, "01", asset.sha256,
            asset.size, 1, 3, 2, 8000, PlayIntent.PAUSED, 100)
        db.saveViewing(point, round)
        dao.publish(OfflineFile(asset, "one", "样片", "合成", null, 1L))
        db.viewing().add(HistoryEntry(localId = other, videoId = "01", watchedMs = System.currentTimeMillis(), positionMs = 1))
        fixture.reopen()
        assertEquals(setOf("01"), repo.inactive(access))
        val restored = fixture.db.round(point)!!
        assertEquals(OFFLINE_SOURCE, restored.source)
        assertEquals(round.ids, restored.ids)
        assertEquals(point, fixture.db.viewing().point(id))
        val playback = PlaybackQueue.restore(restored, point.videoId, point.pass, true)!!
        assertTrue(playback.move(true))
        assertEquals("00", playback.turn.id)
        assertTrue(playback.move(true))
        assertTrue(playback.round.shuffled)
    }

    @Test fun localAgeRemovalAndVersionGuard() = scenario(3) {
        val old = 1L
        val files = dao.assets(id).sortedBy { it.videoId }.map {
            OfflineFile(it, it.videoId, "快照", "作者", null, old)
        }
        files.forEach { dao.publish(it) }
        val watched = db.viewing()
        watched.mark(WatchedVideo(id, "00"))
        watched.add(HistoryEntry(localId = id, videoId = "00", watchedMs = old, positionMs = 1))
        assertEquals(setOf("00", "01", "02"), repo.inactive(access))
        watched.clearHistory(id)
        assertEquals(setOf("01", "02"), repo.inactive(access))
        assertTrue(runCatching { repo.manage(access, files, setOf("00"), false) }.isFailure)
        assertTrue(dao.excluded(id).isEmpty())
        dao.publish(files.last().copy(token = "new"))
        assertTrue(runCatching { repo.manage(access, files, emptySet(), false) }.isFailure)
        assertEquals(3, dao.files(id).size)
        assertTrue(dao.excluded(id).isEmpty())
        val cards = repo.cards(access).first()
        assertEquals(listOf("00", "01", "02"), cards.map { it.videoId })
        assertTrue(cards.all { it.cover == null && it.description == "快照" })
        val oldPreview = repo.preview(access, null)
        val oldFile = files.first().copy(asset = files.first().asset.copy(size = 1))
        dao.publish(oldFile)
        repo.manage(access, listOf(oldFile), emptySet(), true)
        assertEquals(oldFile, dao.file(id, "00"))
        assertEquals(files.first().asset, dao.task(id, "00")!!.asset)
        dao.publish(files.first())
        fixture.apply(Sample(1, sequence = 2))
        assertTrue(runCatching { repo.preview(access, oldPreview.source) }.isFailure)
        val next = Access(fixture.dao.find(demo)!!.revision, 2)
        state.value = LibraryState(demo, revision = next.revision, session = 2)
        assertTrue(repo.cards(access).first().isEmpty())
        val refreshed = repo.cards(next).first()
        assertNotNull(refreshed.first().cover)
        assertEquals(cards.drop(1), refreshed.drop(1))
        repo.manage(next, files.take(2), emptySet(), false)
        assertEquals(setOf("00", "01"), dao.excluded(id).toSet())
    }
}
