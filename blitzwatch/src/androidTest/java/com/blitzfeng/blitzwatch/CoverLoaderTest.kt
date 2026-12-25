@file:OptIn(coil.annotation.ExperimentalCoilApi::class)

package com.blitzfeng.blitzwatch

import androidx.test.platform.app.InstrumentationRegistry
import coil.disk.DiskCache
import com.blitzfeng.blitzwatch.data.library.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

internal class CoverLoaderTest {
    private val revision = HomeRevision(demo, "test", 1, "v1", "fixture", 1)
    private fun disk(limit: Long = 256L * 1024 * 1024) = DiskCache.Builder()
        .directory(File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "test-${UUID.randomUUID()}"))
        .maxSizeBytes(limit).build()

    @Test fun dedupOfflineChangedIsolationAndSampling() = runBlocking {
        val storage = disk()
        val requests = AtomicInteger()
        val large = landscape(1, 1600)
        val changed = landscape(2)
        val loader = CoverLoader(this, { storage }) { _, cover ->
            requests.incrementAndGet()
            delay(50)
            if (cover == large.reference()) large else changed
        }
        val a = large.reference()
        val images = List(8) { async { loader.load(revision, a) } }.awaitAll()
        assertEquals(1, requests.get())
        assertTrue(images.all { it === images.first() })
        assertTrue(images.first()!!.height <= 1024)
        val offline = CoverLoader(this, { storage }) { _, _ -> error("断网") }
        assertNotNull(offline.load(revision.copy(sequence = 2), a))
        assertNull(offline.load(revision, changed.reference()))
        for (other in listOf(demo.copy(accountId = 9), demo.copy(site = "https://localhost/"), demo.copy(libraryId = "new"))) {
            assertNull(offline.load(revision.copy(scope = other), a))
        }
        assertNotNull(loader.load(revision, changed.reference()))
        assertEquals(2, requests.get())
        storage.clear()
    }

    @Test fun corruptCancelAndEvict() = runBlocking {
        val images = (0..7).map { landscape(it) }.associateBy { it.reference() }
        val storage = disk(images.values.maxOf { it.size }.toLong() * 2)
        val entered = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val hanging = CoverLoader(this, { storage }) { _, _ ->
            entered.complete(Unit)
            try { awaitCancellation() } finally { stopped.complete(Unit) }
        }
        val job = launch { hanging.load(revision, images.keys.first()) }
        withTimeout(5000) { entered.await() }
        job.cancelAndJoin()
        withTimeout(5000) { stopped.await() }
        val bad = byteArrayOf(1, 2, 3)
        val broken = CoverLoader(this, { storage }) { _, _ -> bad }
        assertNull(broken.load(revision, bad.reference()))
        assertEquals(0L, storage.size)
        val running = AtomicInteger()
        val max = AtomicInteger()
        val loader = CoverLoader(this, { storage }) { _, cover ->
            val active = running.incrementAndGet()
            synchronized(max) { max.set(maxOf(active, max.get())) }
            delay(50)
            running.decrementAndGet()
            images.getValue(cover)
        }
        images.keys.map { async { loader.load(revision, it) } }.awaitAll().forEach { assertNotNull(it) }
        assertTrue(max.get() in 1..3)
        withTimeout(5000) { while (storage.size > storage.maxSize) delay(20) }
        val offline = CoverLoader(this, { storage }) { _, _ -> error("断网") }
        val hits = images.keys.count { offline.load(revision, it) != null }
        assertTrue(hits in 1 until images.size)
        storage.clear()
    }
}
