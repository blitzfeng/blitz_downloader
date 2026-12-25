package com.blitzfeng.blitzwatch.playback

import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.data.library.DownloadStatus.*
import com.blitzfeng.blitzwatch.data.library.OfflineCommand.*
import java.io.File
import okio.ByteString.Companion.toByteString
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class OfflineTest {
    @get:Rule val temp = TemporaryFolder()
    private val asset = Asset("local", "000000000000000000012", "video", "film.mp4", "abcd".encodeUtf8().sha256().hex(), 4)
    private val task = DownloadTask(asset, false)
    private val file = OfflineFile(asset, task.token, "合成", "作者", null)

    @Test fun replacementDropsOnlyStaleSelectionAndPreservesConfirmationSnapshot() {
        val other = file.copy(asset = asset.copy(videoId = "other"), token = "other")
        val snapshot = CopySelection(setOf(file, other), setOf(asset.videoId, "other"))
        val before = snapshot.files.associateBy { it.asset.videoId }
        assertTrue(snapshot.covers(before))
        assertSame(snapshot, snapshot.current(before))
        val next = before + (asset.videoId to file.copy(token = "replacement"))
        assertFalse(snapshot.covers(next))
        val remaining = snapshot.current(next)
        assertEquals(CopySelection(setOf(other), setOf("other")), remaining)
        assertFalse(remaining.covers(next))
        assertEquals(2, snapshot.files.size)
        assertNotEquals(snapshot, remaining)
        assertEquals(CopySelection(), remaining.current(emptyMap()))
        assertFalse(CopySelection().covers(emptyMap()))
    }

    @Test fun shortcutRequiresReliableLocalEvidence() {
        val now = 40L * 86400000
        val old = CopyAge("00", now - 30L * 86400000, false, null)
        assertTrue(old.eligible(now))
        assertFalse(old.eligible(now - 1))
        assertFalse(old.copy(watched = true).eligible(now))
        assertFalse(old.copy(savedMs = null).eligible(now))
        assertFalse(old.copy(savedMs = now).eligible(now))
        assertFalse(old.copy(lastMs = now + 1).eligible(now))
        assertTrue(old.copy(watched = true, lastMs = old.savedMs).eligible(now))
        assertFalse(old.copy(watched = true, lastMs = old.savedMs!! + 1).eligible(now))
    }

    @Test fun loweringQuotaRevokesExcessBeforeNextWrite() {
        for (bad in listOf("", "0", "-1", "2.4", " 2", "8589934592", Long.MAX_VALUE.toString())) assertNull(parseQuota(bad))
        assertEquals(GB, parseQuota("1"))
        val budget = OfflineBudget(false)
        assertTrue(budget.acquire("a", GB, GB, 20 * GB))
        assertTrue(budget.acquire("b", GB, GB, 20 * GB))
        budget.adjust(2 * GB, GB)
        assertEquals(GB, budget.pending)
        assertTrue(runCatching { budget.write("b", 1, 20 * GB) { fail() } }.exceptionOrNull() is NoSpace)
        budget.write("a", 1, 20 * GB) {}
        assertFalse(budget.acquire("c", 1, GB + 1, 20 * GB))
    }

    @Test fun publishSampleClearCacheAndReopen() = runBlocking {
        val sample = File("../app/src/androidTest/assets/video-tap.mp4").readBytes()
        val target = asset.copy(size = sample.size.toLong(), sha256 = sample.toByteString().sha256().hex())
        val download = DownloadTask(target, true)
        val copy = file.copy(asset = target, token = download.token)
        val disk = OfflineFiles(temp.newFolder())
        val cache = temp.newFile().apply { writeBytes(sample) }
        val part = disk.part(download)
        part.parentFile!!.mkdirs()
        part.outputStream().use { output ->
            copyGaps(target.size, 0, { _, buffer ->
                cache.inputStream().use { it.read(buffer).toLong() }
            }, { error("禁止联网") }, {}) { _, bytes, n, _ -> output.write(bytes, 0, n) }
        }
        disk.stage(download, copy)
        assertTrue(cache.delete())
        val published = disk.media(copy)
        assertTrue(published.verified(target))
        assertArrayEquals(sample, published.readBytes())
        published.copyTo(File("build/offline-test/published.mp4"), overwrite = true)
        Unit
    }

    @Test fun scopeAndGeneration() {
        val scope = LibraryScope("https://localhost", 7, "demo")
        val rev = HomeRevision(scope, "local", 1, "v1", "hash", 1)
        val state = LibraryState(scope, revision = rev, session = 1)
        val access = Access(rev, 1)
        assertTrue(access.valid(state))
        assertFalse(access.valid(state.copy(problem = Problem.EXPIRED)))
        assertFalse(access.valid(state.copy(scope = scope.copy(accountId = 8))))
        assertFalse(access.valid(state.copy(session = 3)))
        assertFalse(access.valid(state.copy(revision = rev.copy(sequence = 2))))
        assertFalse(asset.sameVersion(asset.copy(videoId = "12")))
        assertFalse(asset.sameVersion(asset.copy(localId = "other")))
        assertEquals(task.token, plan(asset, task, null, true)!!.token)
        assertTrue(task.accepts(task, access, state, true))
        assertFalse(task.accepts(task, access, state.copy(session = 2), true))
        assertFalse(task.accepts(task, access, state.copy(problem = Problem.UNLOCK), true))
        assertFalse(task.accepts(task, access, state, false))
        assertFalse(task.copy(status = PAUSED).accepts(task, access, state, true))
        val cancelled = task.control(CANCEL, true)!!
        assertFalse(cancelled.accepts(task, access, state, true))
        val replacement = plan(asset, null, null, true, true)!!
        assertFalse(replacement.accepts(task, access, state, true))
        assertNotEquals(task.token, cancelled.token)
        assertEquals(CANCELLED, plan(asset, cancelled, null, true)!!.status)
        assertNull(plan(asset, cancelled, null, false))
        assertNotEquals(task.token, plan(asset, cancelled, null, true, true)!!.token)
    }

    @Test fun wholeOldCopyAndSameVersionFallback() {
        val rev = HomeRevision(LibraryScope("https://localhost", 7, "demo"), "local", 1, "v1", "hash", 1)
        val old = Film(asset, "合成", "作者", emptyList(), null)
        val newer = old.copy(asset = asset.copy(sha256 = "new"))
        val copy = LocalCopy(old, temp.newFile().apply { writeText("abcd") })
        val point = PlaybackPoint("local", RECENT, "round", "合成", false, asset.videoId, asset.sha256,
            asset.size, 0, 1, 1, 100, PlayIntent.PLAY, 1)
        assertTrue(copy.matches(rev, asset.videoId, null, null))
        assertTrue(copy.matches(rev, asset.videoId, old, point))
        assertFalse(copy.matches(rev, asset.videoId, newer, null))
        assertFalse(copy.matches(rev, asset.videoId, null, point.copy(sha256 = "new")))
        assertTrue(copy.matches(rev, asset.videoId, null, point.copy(videoId = "other", sha256 = "new")))
        assertFalse(copy.matches(rev.copy(localId = "other"), asset.videoId, null, null))
        copy.file.writeText("abc")
        assertFalse(copy.matches(rev, asset.videoId, old, point))
    }

    @Test fun manualDemandPauseAndNetwork() {
        val manual = plan(asset, task, null, true, true)!!
        assertEquals(manual, plan(asset, manual, null, false))
        assertNull(plan(asset, task, null, false))
        val paused = manual.copy(written = 2).control(PAUSE, false)!!
        assertEquals(paused, paused.recover(true))
        assertEquals(2L, paused.control(CONTINUE, false)!!.written)
        assertEquals(WAITING, manual.copy(status = WAITING).recover(false).status)
        assertEquals(QUEUED, manual.copy(status = WAITING).recover(true).status)
        assertEquals(FAILED, manual.copy(status = FAILED).recover(true).status)
        assertNull(manual.control(CANCEL, false))
        assertNull(plan(asset.copy(path = "new"), null, file, true))
        val next = asset.copy(sha256 = "new")
        assertNull(plan(next, null, file, false))
        assertEquals(next, plan(next, null, file, true)!!.asset)
        assertEquals(next, plan(next, null, file, false, true)!!.asset)
        assertEquals(PAUSED, plan(next, paused, file, true)!!.status)
        assertEquals(0L, plan(next, paused, file, true)!!.written)
    }

    @Test fun spacePeakAndConcurrentCommitments() {
        assertFalse(carStorage(false, 360))
        assertTrue(carStorage(true, 360))
        assertTrue(carStorage(false, 720))
        assertEquals(10 * GB, quota(false))
        assertEquals(30 * GB, quota(true))
        val budget = OfflineBudget(true)
        assertTrue(budget.acquire("first", GB / 2, 3 * GB, 12 * GB))
        assertFalse(budget.acquire("tooBig", GB * 3 / 2 + 1, 3 * GB, 12 * GB))
        assertTrue(budget.acquire("second", GB * 3 / 2, 3 * GB, 12 * GB))
        assertThrows(NoSpace::class.java) { budget.write("first", 1, 12 * GB - 1) { fail() } }
        assertThrows(java.io.IOException::class.java) {
            budget.write("first", 1024, 12 * GB) { throw java.io.IOException("ENOSPC") }
        }
        assertEquals(2 * GB, budget.pending)
        budget.write("first", 1024, 12 * GB) {}
        assertEquals(2 * GB - 1024, budget.pending)
        budget.release("first")
        budget.release("second")
        assertFalse(budget.acquire("update", GB, 29 * GB + 1, 100 * GB))
        assertTrue(budget.acquire("update", GB, 29 * GB, 100 * GB))
        assertFalse(budget.acquire("other", 1, 29 * GB, 100 * GB))
        assertFalse(OfflineBudget(false).acquire("phone", 1, 0, 5 * GB))
    }

    @Test fun restartRetentionCrashAndRelease() {
        val disk = OfflineFiles(temp.root)
        val part = disk.part(task)
        part.parentFile!!.mkdirs()
        part.writeText("abcdEXTRA")
        assertEquals(4L, part.resumeOffset(4, 4))
        disk.stage(task, file)
        val old = disk.media(file)
        assertTrue(disk.retain(old))
        val update = DownloadTask(asset.copy(sha256 = "wxyz".encodeUtf8().sha256().hex()), true)
        val replacement = file.copy(asset = update.asset, token = update.token)
        val next = disk.part(update)
        next.writeText("bad!")
        assertThrows(Corrupt::class.java) { disk.stage(update, replacement) }
        assertTrue(old.verified(asset))
        next.writeText("wx")
        assertEquals(2L, next.resumeOffset(3, 4))
        next.appendText("yz")
        disk.stage(update, replacement)
        val newer = disk.media(replacement)
        disk.sweep(asset.localId, setOf(old))
        assertFalse(newer.exists())
        assertTrue(old.verified(asset))
        next.writeText("wxyz")
        disk.stage(update, replacement)
        disk.sweep(asset.localId, setOf(newer))
        assertEquals(4L, disk.pending())
        assertEquals("abcd", old.readText())
        disk.release(old)
        assertFalse(old.exists())
        assertEquals("wxyz", newer.readText())
        newer.writeText("xxxx")
        assertFalse(newer.verified(update.asset))
    }

    @Test fun threeTasksAndWatermarks() {
        val tasks = (1..3).map { DownloadTask(asset.copy(videoId = "$it"), false) }
        var stable = false
        for ((buffer, expected) in listOf(8000L to 2, 3001L to 2, 3000L to 0, 7999L to 0, 8000L to 2)) {
            stable = allowNext(stable, true, buffer, false)
            assertEquals(expected, runnable(tasks, !stable, false).size)
        }
        assertTrue(runnable(tasks, false, true).isEmpty())
        assertEquals(listOf("3"), runnable(tasks.take(2) + tasks.last().copy(manual = true), false, true).map { it.asset.videoId })
    }

    @Test fun mixedQueueAndRandomOneRound() {
        val ids = "ABCDEF".map { it.toString() }
        val playable = setOf("A","D") + setOf("B","D","E")
        for (seed in 0..30) {
            val queue = PlaybackQueue.start(ids, "A", seed != 0, false, random = Random(seed))!!
            val expected = queue.round.ids.filter { it in playable }
            val played = mutableListOf("A")
            while (true) {
                val candidate = queue.candidates(true).firstOrNull { it.id in playable } ?: break
                queue.accept(candidate)
                played += queue.turn.id
            }
            assertEquals(expected, played)
            if (seed == 0) assertEquals("ABDE", played.joinToString(""))
            assertEquals(played.distinct(), played)
        }
        val empty = PlaybackQueue.start(listOf("C","F"), "C", true, true)!!
        assertEquals(2, empty.candidates(true).count())
        assertNull(empty.candidates(true).firstOrNull { it.id in playable })
    }
}
