package com.blitzfeng.blitzwatch

import com.blitz.core.cloud.Item
import com.blitz.core.cloud.Label
import com.blitz.core.cloud.Member
import com.blitzfeng.blitzwatch.data.VideoCandidate
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

internal class NasDatabaseTest {
    @Test fun identicalShortVideosOnTwoSourcesDoNotShareHistory() = runBlocking {
        LibraryFixture().use { fixture ->
            val sample = Sample(3)
            val vps = fixture.apply(sample).library
            val repo = MediaLibraryRepository(this, { fixture.db }, { error("不访问 VPS") }) { false }
            repo.loadShort = { _, needs -> sample.decode().takeIf { needs(it.commit) } }
            val scope = demo.copy(libraryId = "short:demo")
            // 上次已选择此库但首轮导入未完成，关闭启动检查也不能卡在空页。
            repo.activate(scope, false)
            val home = requireNotNull(withTimeout(5000) { repo.state.first { !it.busy } }.revision)
            assertNotEquals(vps.localId, home.localId)
            val asset = requireNotNull(fixture.db.film(home, "00")?.asset)
            val queue = Round("全部", listOf("00"), listOf("00"), false)
            val point = PlaybackPoint(home.localId, RECENT, queue.key, queue.source, false, "00",
                asset.sha256, asset.size, 0, 1, 1, 7000, PlayIntent.PAUSED, 15)
            fixture.db.saveViewing(point, queue)
            fixture.reopen()
            assertNull(fixture.db.viewing().point(vps.localId))
            assertNotNull(fixture.db.viewing().point(home.localId))
            repo.activate(null, false)
        }
    }

    @Test fun homePlaylistsSeparateManualEditsAndRetainPersonalQueueAfterDenial() = runBlocking {
        LibraryFixture().use { fixture ->
            val owner = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val repo = MediaLibraryRepository(owner, { fixture.db }, { error("不应访问 VPS") }) { false }
                repo.loadShort = { _, _ -> Sample(3, cover = false).decode() }
                val manual = demo.copy(libraryId = "short:demo")
                val personal = HomeAccount.personal(Session(parseSite(demo.site), manual.accountId, "personal"),
                    "https://coordinator.invalid/", "home").scope(manual.libraryId)
                val sessions = java.util.concurrent.CopyOnWriteArrayList<LibraryScope>()
                val sync = SyncCoordinator(owner, { fixture.db }, repo.state) { scope, _ ->
                    sessions.add(scope)
                    throw SyncFailure(SyncIssue.DENIED)
                }
                repo.sync = sync
                suspend fun open(scope: LibraryScope): PlaylistRepository {
                    repo.activate(scope, true)
                    val state = withTimeout(5000) { repo.state.first { !it.busy } }
                    return repo.playlists(requireNotNull(state.revision), state.session)
                }
                val local = open(manual)
                val list = local.create("本机", listOf("02", "00"), auto = true)
                val receipt = requireNotNull(local.quick("01"))
                val query = VideoQuery(playlist = list)
                assertEquals(listOf("02", "00", "01"), local.start(query)?.ids)
                local.change(receipt)
                assertEquals(listOf("02", "00"), local.start(query)?.ids)
                assertFalse(local.observe().first().single().autoOffline)
                assertTrue(fixture.db.playlists().pending(local.revision.localId).isEmpty())
                val home = open(personal)
                assertTrue(home.observe().first().isEmpty())
                val history = fixture.db.sync().history(home.revision.localId)
                suspend fun waitFor(reason: String) = withTimeout(5000) {
                    history.first { records -> records.any { it.reason == reason && it.summary == SyncIssue.DENIED.hint } }
                }
                waitFor("保存配置")
                home.create("家庭", listOf("00"))
                waitFor("编辑")
                sync.trigger("立即同步")
                waitFor("立即同步")
                assertTrue(sessions.all { it == personal && it.shortLibraryId == "demo" })
                assertEquals("本机", open(manual).observe().first().single().name)
                assertEquals(1, fixture.db.playlists().pending(home.revision.localId).size)
                val vps = fixture.apply(Sample(3, cover = false)).library
                assertTrue(fixture.db.playlists().active(vps.localId).isEmpty())
                assertTrue(fixture.db.playlists().pending(vps.localId).isEmpty())
            } finally {
                owner.cancel()
            }
        }
    }

    @Test fun importReopenRejectConflictAndIsolateProgress() = runBlocking {
        LibraryFixture().use { fixture ->
            val album = demo.copy(libraryId = HomeSource.Collections.libraryId)
            val media = demo.copy(libraryId = HomeSource.Media.libraryId)
            var edition = "a"
            var version = "c"
            val repo = MediaLibraryRepository(this, { fixture.db }, { error("不读取 v1") }) { true }
            repo.loadHome = { scope ->
                val rows = listOf("2", "1").map { id ->
                    val asset = Member(1, "video", "${scope.homeSource!!.name}/合集/$id.mp4", 10, version.repeat(64))
                    val item = Item(id, "合集", emptyList(), "video", "视频$id", 123L, null, null,
                        false, false, false, null, listOf(asset), null)
                    VideoCandidate(item, Label("合集", "我的合集"), emptyList(),
                        if (id == "2") Member(1, "album_cover", "test.jpg", 8, "d".repeat(64)) else null)
                }
                HomeIndex(edition.repeat(32), version.repeat(64), 1, rows)
            }
            suspend fun open(scope: LibraryScope): LibraryState {
                repo.activate(scope, true)
                return withTimeout(5000) { repo.state.first { !it.busy } }
            }
            val revision = requireNotNull(open(album).revision)
            val id = revision.localId
            val queue = Round("合集", listOf("2", "1"), listOf("2", "1"), false)
            val point = PlaybackPoint(id, RECENT, queue.key, queue.source, false, "2", version.repeat(64), 10,
                0, 2, 1, 7000, PlayIntent.PAUSED, 15)
            fixture.db.saveViewing(point, queue)
            fixture.reopen()
            val playlist = fixture.dao.homeRows(id)
            assertEquals(listOf("2", "1"), playlist.map { it.videoId })
            assertEquals("test.jpg", playlist.first().album?.path)
            assertTrue(playlist.first().resumable)
            val other = requireNotNull(open(media).revision)
            assertNotEquals(id, other.localId)
            assertTrue(fixture.dao.homeRows(other.localId).all { it.positionMs == null })
            assertNull(fixture.db.viewing().point(other.localId))
            version = "e"
            val conflict = open(album)
            assertEquals(Problem.REVISION, conflict.problem)
            assertEquals(revision, conflict.revision)
            assertEquals(7000L, fixture.dao.homeRows(id).first().positionMs)
            edition = "b"
            val replaced = requireNotNull(open(album).revision)
            assertEquals(id, replaced.localId)
            assertNull(fixture.dao.homeRows(id).first().positionMs)
            assertFalse(point.matches(fixture.db.film(replaced, "2")?.asset))
        }
    }
}
