package com.blitzfeng.blitzwatch

import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.blitzwatch.data.library.OfflineCommand.*
import com.blitzfeng.blitzwatch.playback.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

internal class OfflineRepositoryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun membershipsReopenPauseAndExclusion() = runBlocking {
        val root = File(context.noBackupFilesDir, "offline-${UUID.randomUUID()}")
        val cache = PlaybackCache(context, File(context.cacheDir, "cache-${UUID.randomUUID()}"), { 50 * GB })
        var owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            PlaybackSite(sizes = listOf(16000, 17000, 18000)).use { site ->
                LibraryFixture().use { f ->
                    val revision = f.apply(Sample(3, movies = site.movies), site.scope).library.revision
                    val id = revision.localId
                    val access = Access(revision, 1)
                    val state = MutableStateFlow(LibraryState(site.scope, revision = revision, session = 1))
                    val network = MutableStateFlow(false)
                    val lists = PlaylistRepository({ f.db }, revision, 1) { state.value }
                    fun open() = OfflineRepository(owner, { f.db }, state, cache, root, { network.value }, site.cloud::video)
                    var repo = open()
                    suspend fun waitFor(test: (OfflineState) -> Boolean) = withTimeout(15000) {
                        repo.state.first { it.access == access && test(it) }
                    }
                    suspend fun reopen() {
                        owner.coroutineContext.job.cancelAndJoin()
                        f.reopen()
                        owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                        repo = open()
                    }
                    val first = lists.create("甲", listOf("00", "01"), true)
                    val second = lists.create("乙", listOf("00"))
                    suspend fun version(key: String) = f.db.playlists().find(id, key)!!.revision
                    val pending = f.db.playlists().pending(id)
                    lists.automatic(second, version(second), true)
                    assertEquals(pending, f.db.playlists().pending(id))
                    val waiting = waitFor { it.tasks.size == 2 && it.tasks.values.all { row -> row.status == DownloadStatus.WAITING } }
                    val token = waiting.tasks.getValue("01").token
                    repo.command(access, "01", PAUSE, token).join()
                    lists.add(first, version(first), listOf("02"))
                    waitFor { "02" in it.tasks }
                    val removal = lists.save(first, version(first), listOf("01"))!!
                    waitFor { "02" !in it.tasks && "00" in it.tasks }
                    lists.undo(removal)
                    waitFor { "02" in it.tasks }
                    lists.save(first, version(first), listOf("00", "01"))
                    reopen()
                    network.value = true
                    val ready = waitFor { "00" in it.files && it.tasks["01"]?.status == DownloadStatus.PAUSED }
                    assertEquals(1, site.paths.size)
                    repo.command(access, "00", REMOVE, ready.files.getValue("00").token).join()
                    waitFor { "00" in it.excluded && it.files.isEmpty() }
                    reopen()
                    lists.create("丙", listOf("00"), true)
                    lists.delete(second, version(second))
                    lists.restore(second, version(second), "乙")
                    assertFalse(f.db.playlists().find(id, second)!!.autoOffline)
                    waitFor { "00" in it.excluded && "00" !in it.tasks }
                    assertNull(repo.find(revision, "00"))
                    repo.command(access, "00", DOWNLOAD).join()
                    repo.command(access, "00", DOWNLOAD).join()
                    waitFor { "00" in it.files && it.excluded.isEmpty() }
                    repo.command(access, "01", CONTINUE, token).join()
                    waitFor { it.files.size == 2 }
                    cache.adjust(clear = true)
                    assertNotNull(repo.find(revision, "01"))
                    state.value = LibraryState(session = 2)
                    withTimeout(5000) { repo.state.first { it.access == null } }
                    assertNull(repo.find(revision, "00"))
                    assertEquals(2, f.db.offline().files(id).size)
                    assertNull(f.db.viewing().last(id))
                    owner.coroutineContext.job.cancelAndJoin()
                }
            }
        } finally {
            owner.coroutineContext.job.cancelAndJoin()
            cache.release()
            root.deleteRecursively()
        }
        Unit
    }
}
