package com.blitzfeng.blitzwatch

import com.blitzfeng.blitzwatch.data.library.*
import androidx.room.withTransaction
import com.blitzfeng.blitzwatch.data.connection.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class PlaylistTest {
    @Test fun pageValidationIsAtomicAndRollbackNeedsReview() = runBlocking {
        LibraryFixture().use { f ->
            val rev = f.apply(Sample(2)).library.revision
            val id = rev.localId
            val db = f.db
            val dao = db.sync()
            val local = db.playlists()
            val key = java.util.UUID.randomUUID().toString()
            val live = RemoteList(key, 5, "合成", 1, 1, null, null, listOf(RemoteMember("00", key)))
            suspend fun page(cursor: Long, row: RemoteList, second: RemoteList? = null, snapshot: Boolean = false) {
                db.withTransaction {
                    val events = listOfNotNull(row, second).map { Event(it.id, it.version, it) }
                    SyncProjection(db, id).apply(PlaylistAccess("family", "g", cursor, true, ""),
                        Page(cursor, false, events), snapshot, dao.position(id))
                }
            }
            suspend fun state() = listOf(dao.position(id), local.find(id, key), dao.confirmed(id, key), dao.members(id, key))
            suspend fun reject(cursor: Long, row: RemoteList, second: RemoteList? = null, snapshot: Boolean = false) {
                val before = state()
                assertTrue(runCatching { page(cursor, row, second, snapshot) }.exceptionOrNull() is SyncFailure)
                assertEquals(before, state())
            }
            page(5, live, snapshot = true)
            assertNull(local.quickTarget(id))
            local.rememberTarget(QuickTarget(id, key))
            local.write(local.find(id, key)!!.copy(autoOffline = true, recent = true))
            val edit = live.copy(version = 6, name = "编辑")
            val now = System.currentTimeMillis()
            reject(6, edit.copy(epoch = 2))
            reject(6, live.copy(version = 6, deleted = now))
            reject(7, live.copy(version = 6, deleted = now, epoch = 2), live.copy(version = 7, epoch = 3))
            reject(5, live.copy(name = "篡改"), snapshot = true)
            reject(5, edit, snapshot = true)
            reject(5, live.copy(id = java.util.UUID.randomUUID().toString()), snapshot = true)
            page(6, edit)
            reject(6, edit)
            reject(7, edit)
            assertTrue(local.find(id, key)!!.let { it.autoOffline && it.recent })
            assertEquals("编辑", local.quickTarget(id)!!.name)
            val deleted = edit.copy(version = 7, epoch = 2, deleted = now)
            page(7, deleted)
            assertTrue(local.find(id, key)!!.let { !it.autoOffline && !it.recent })
            val restored = deleted.copy(version = 8, deleted = null)
            reject(8, deleted.copy(version = 8))
            reject(8, restored.copy(members = emptyList()))
            page(8, restored)
            assertNull(local.quickTarget(id))
            val repo = PlaylistRepository({ db }, rev, 0) { LibraryState(demo, revision = rev) }
            repo.rename(key, local.find(id, key)!!.revision, "本机修改")
            page(5, live, snapshot = true)
            assertEquals(5L, dao.position(id)!!.cursor)
            assertEquals("本机修改", local.find(id, key)!!.name)
            assertEquals("REVIEW", dao.frozen(local.pending(id).single().operationId)!!.problem)
        }
    }

    @Test fun completeResultsTransactionsIsolationAndReplay() = runBlocking {
        LibraryFixture().use { f ->
            val rev = f.apply(Sample(10000)).library.revision
            val id = rev.localId
            var state = LibraryState(demo, revision = rev)
            val repo = PlaylistRepository({ f.db }, rev, 0) { state }
            val query = VideoQuery(keyword = "合成", order = VideoOrder.LIKES)
            val all = f.db.orderedIds(rev, query)!!
            assertEquals(10000, all.size)
            val list = repo.create(" 旅程 ", all + all.first())
            val other = repo.create("空表")
            assertTrue(runCatching { repo.create("  ") }.isFailure)
            assertTrue(runCatching { repo.create("旅程") }.isFailure)
            val manual = VideoQuery(playlist = list)
            assertEquals(all, f.db.orderedIds(rev, manual))
            assertEquals(all.last(), f.db.window(rev, 0, all.last(), manual)!![9999]!!.videoId)
            assertEquals(all, f.db.orderedIds(rev, manual.copy(order = VideoOrder.LIKES, manual = false)))
            repo.sortLists(listOf(list, other), listOf(other, list))
            assertEquals(listOf(0, 10000), repo.observe().first().map { it.count })
            val sql = f.db.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER fail_op BEFORE INSERT ON sync_operations BEGIN SELECT RAISE(ABORT,'rollback'); END")
            assertTrue(runCatching { repo.add(other, 2, all.take(4)) }.isFailure)
            sql.execSQL("DROP TRIGGER fail_op")
            assertEquals(0, repo.members(other, 2).size)
            assertEquals(list, f.db.playlists().quickTarget(id)!!.playlistId)
            repo.add(other, 2, all.take(3) + all.first())
            assertTrue(runCatching { repo.save(other, 2, emptyList()) }.isFailure)
            val undo = repo.save(other, 3, listOf(all[2], all[0]))!!
            repo.add(other, 4, listOf(all[3]))
            repo.undo(undo)
            repo.undo(undo)
            repo.rename(other, 6, "新名字")
            f.reopen()
            val dao = f.db.playlists()
            assertEquals(other, dao.quickTarget(id)!!.playlistId)
            val pending = dao.pending(id)
            assertEquals(listOf("create", "create", "order", "order", "append", "edit", "append", "undo", "rename"),
                pending.map { it.kind })
            assertEquals(pending.size, pending.distinctBy { it.operationId }.size)
            assertTrue(pending.zipWithNext().all { it.first.sequence < it.second.sequence })
            assertTrue(pending.all { it.format == 1 && it.baseVersion == null })
            val replay = mutableMapOf<String, MutableMap<String, Int>>()
            for (edit in pending) {
                val items = replay.getOrPut(edit.playlistId) { mutableMapOf() }
                for (arg in dao.arguments(id, edit.operationId)) {
                    if (arg.ordinal == null) items.remove(arg.videoId) else items[arg.videoId] = arg.ordinal
                }
            }
            fun ids(key: String) = replay.getValue(key).entries.sortedBy { it.value }.map { it.key }
            assertEquals(all, ids(list))
            assertEquals(listOf(all[2], all[1], all[0], all[3]), ids(other))
            assertEquals(ids(other), repo.members(other, 7).map { it.videoId })
            assertEquals("新名字", pending.last().name)
            val second = f.apply(Sample(2), demo.copy(accountId = 8)).library.revision
            state = LibraryState(second.scope, revision = second, session = 1)
            assertTrue(repo.observe().first().isEmpty())
            assertTrue(runCatching { repo.delete(other, 7) }.isFailure)
            val next = PlaylistRepository({ f.db }, second, 1) { state }
            assertTrue(runCatching { next.rename(other, 7, "不应覆盖") }.isFailure)
            next.create("旅程")
            assertNull(next.quick("00"))
            assertEquals(other, dao.quickTarget(id)!!.playlistId)
            assertEquals(1, dao.pending(second.localId).size)
            assertEquals(pending, dao.pending(id))
        }
    }

    @Test fun invalidOnlyAfterCommitAndCleanupRechecksRelation() = runBlocking {
        LibraryFixture().use { f ->
            var rev = f.apply(Sample(4)).library.revision
            fun repo() = PlaylistRepository({ f.db }, rev, 0) { LibraryState(demo, revision = rev) }
            val videos = listOf("03", "02", "01", "00", "资料尚未到达")
            val a = repo().create("甲", videos)
            val b = repo().create("乙", videos)
            f.db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject BEFORE UPDATE ON videos BEGIN SELECT RAISE(ABORT,'test'); END")
            assertTrue(runCatching { f.apply(Sample(2, 2)) }.isFailure)
            assertFalse(repo().members(a, 1).any { it.available == false })
            f.db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject")
            rev = f.apply(Sample(2, 2)).library.revision
            val preview = repo().members(a, 1)
            assertEquals(listOf(false, false, true, true, null), preview.map { it.available })
            assertEquals(f.db.viewing().card(rev.localId, "01")!!.cover, repo().observe().first().first().cover)
            rev = f.apply(Sample(3, 3)).library.revision
            assertEquals(1, repo().clean(a, preview))
            assertEquals(videos.drop(1), repo().members(a, 2).map { it.videoId })
            assertEquals(videos, repo().members(b, 1).map { it.videoId })
            repo().add(a, 2, listOf("03"))
            assertEquals(0, repo().clean(a, preview))
        }
    }

    @Test fun offlineAllowedButExpiredAndStaleSessionBlocked() = runBlocking {
        LibraryFixture().use { f ->
            val rev = f.apply(Sample(2)).library.revision
            var state = LibraryState(demo, revision = rev, problem = com.blitzfeng.blitzwatch.data.connection.Problem.NETWORK)
            val lists = PlaylistRepository({ f.db }, rev, 0) { state }
            val a = lists.create("断网")
            state = state.copy(problem = com.blitzfeng.blitzwatch.data.connection.Problem.EXPIRED)
            assertTrue(lists.observe().first().isEmpty())
            assertTrue(runCatching { lists.add(a, 1, listOf("00")) }.isFailure)
            state = state.copy(problem = null, session = 2)
            assertTrue(runCatching { lists.rename(a, 1, "旧请求") }.isFailure)
            assertEquals(1, f.db.playlists().pending(rev.localId).size)
        }
    }

    @Test fun quickTargetOnlyFollowsUniqueNewMembership() = runBlocking {
        LibraryFixture().use { f ->
            val rev = f.apply(Sample(5)).library.revision
            val id = rev.localId
            val repo = PlaylistRepository({ f.db }, rev, 0) { LibraryState(demo, revision = rev) }
            val a = repo.create("甲", listOf("00"))
            val b = repo.create("乙", listOf("01"))
            val c = repo.create("丙")
            f.db.playlists().markRecent(id, a)
            repo.add(a, 1, listOf("00"))
            repo.assign(repo.assignment("02"), setOf(a, c))
            repo.assign(repo.assignment("03"), setOf(a), create = "丁")
            repo.assign(repo.assignment("00"), emptySet())
            f.reopen()
            val receipt = repo.quick("04")!!
            assertEquals(b, receipt.list)
            assertEquals(a, repo.observe().first().single { it.recent }.playlistId)
            repo.change(receipt, c)
            assertEquals(setOf(c), repo.assignment("04").relations.keys)
            assertEquals(c, repo.quick("04")!!.list)
            repo.assign(repo.assignment("04"), setOf(a, c))
            assertEquals(a, repo.quick("04")!!.list)
        }
    }

    @Test fun quickReceiptsRecycleAndLaterRelationships() = runBlocking {
        LibraryFixture().use { f ->
            val rev = f.apply(Sample(5)).library.revision
            val id = rev.localId
            val repo = PlaylistRepository({ f.db }, rev, 0) { LibraryState(demo, revision = rev) }
            val a = repo.create("甲")
            f.db.playlists().markRecent(id, a)
            assertNull(repo.quick("00"))
            val b = repo.create("乙", listOf("00"))
            repo.add(a, 1, listOf("04"))
            val added = repo.quick("00")!!
            assertNull(repo.quick("00")!!.operation)
            repo.change(added, b)
            assertEquals(setOf(b), repo.assignment("00").relations.keys)
            val second = repo.quick("01")!!
            repo.assign(repo.assignment("01"), emptySet())
            repo.assign(repo.assignment("01"), setOf(a, b))
            assertTrue(runCatching { repo.change(second) }.isFailure)
            assertEquals(setOf(a, b), repo.assignment("01").relations.keys)
            val third = repo.quick("02")!!
            assertTrue(runCatching { repo.change(third, create = "乙") }.isFailure)
            assertEquals(setOf(a), repo.assignment("02").relations.keys)
            repo.change(third, create = "丙")
            assertFalse(a in repo.assignment("02").relations)
            assertEquals("丙", repo.quick("02")!!.name)
            repo.assign(repo.assignment("04"), emptySet())
            repo.assign(repo.assignment("02"), setOf(a))
            assertEquals(a, repo.quick("02")!!.list)
            val row = f.db.playlists().find(id, a)!!
            f.db.playlists().write(row.copy(autoOffline = true))
            repo.delete(a, row.revision)
            repo.create("甲")
            f.reopen()
            assertNull(repo.quick("03"))
            val trash = repo.observe().first().single { it.deleted }
            assertEquals(2, trash.count)
            assertTrue(runCatching { repo.restore(a, trash.revision, "甲") }.isFailure)
            repo.restore(a, trash.revision, "甲二")
            assertFalse(f.db.playlists().find(id, a)!!.autoOffline)
            assertNull(repo.quick("03"))
            assertEquals(setOf(a, b), repo.assignment("01").relations.keys)
            assertEquals(listOf("delete", "create", "restore"), f.db.playlists().pending(id).takeLast(3).map { it.kind })
        }
    }

    @Test fun actualRoundsFilteredPlaybackRemovalAndClear() = runBlocking {
        LibraryFixture().use { f ->
            val rev = f.apply(Sample(4)).library.revision
            val id = rev.localId
            val state = LibraryState(demo, revision = rev)
            val repo = PlaylistRepository({ f.db }, rev, 0) { state }
            val viewing = ViewingStore({ f.db }) { state }
            val token = viewing.begin()
            val ids = listOf("00", "01", "02", "03")
            val a = repo.create("甲", ids)
            val b = repo.create("乙", ids)
            suspend fun watch(key: String, pass: Long, pos: Long, filtered: Boolean = false): PlaybackPoint {
                val query = VideoQuery(playlist = key, author = if (filtered) "1" else null)
                val start = repo.start(query, "01")!!
                val round = Round(start.name, start.ids, start.ids, false, origin = start.origin)
                val asset = f.db.film(rev, "01")!!.asset
                val point = PlaybackPoint(id, RECENT, round.key, round.source, false, "01", asset.sha256,
                    asset.size, round.ids.indexOf("01"), round.ids.size, pass, pos, PlayIntent.PAUSED, 100, start.origin)
                assertTrue(viewing.record(token, 0, point, round).await())
                return point
            }
            val point = watch(a, 2, 8000).let { it.copy(purpose = it.origin!!.purpose) }
            val other = watch(b, 1, 1000).let { it.copy(purpose = it.origin!!.purpose) }
            val filter = watch(a, 3, 5000, true)
            f.reopen()
            assertEquals(point, f.db.viewing().point(id, point.purpose))
            assertEquals(other, f.db.viewing().point(id, other.purpose))
            assertEquals(filter, f.db.viewing().point(id))
            assertEquals(listOf("01", "03"), f.db.round(filter)!!.ids)
            assertEquals(a, repo.observe().first().single { it.recent }.playlistId)
            assertEquals(2, f.db.playlists().pending(id).size)
            val query = VideoQuery(playlist = a)
            repo.save(a, 1, ids.reversed())
            assertEquals(point, repo.start(query, point = point)!!.resume)
            repo.save(a, 2, listOf("03", "00"))
            val next = repo.start(query, point = point)!!
            assertEquals("03", next.selected)
            assertNull(next.resume)
            repo.save(a, 3, listOf("00"))
            assertNull(repo.start(query, point = point))
            assertEquals(ids, f.db.round(point)!!.ids)
            val pending = f.db.playlists().pending(id)
            assertTrue(viewing.clear(id, 0, false).await())
            assertEquals(point, f.db.viewing().point(id, point.purpose))
            val prepared = repo.start(VideoQuery(playlist = b), point = other)!!
            assertTrue(viewing.clear(id, 0, true).await())
            assertTrue(runCatching { repo.verify(prepared) }.isFailure)
            for (purpose in listOf(RECENT, point.purpose, other.purpose)) {
                assertNull(f.db.viewing().point(id, purpose))
                assertTrue(f.db.viewing().rows(id, purpose).isEmpty())
            }
            assertEquals(pending, f.db.playlists().pending(id))
        }
    }
}
