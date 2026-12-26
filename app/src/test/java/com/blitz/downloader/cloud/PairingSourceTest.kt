package com.blitz.downloader.cloud

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PairingSourceTest {
    private fun config(path: String = "prefix/dav/", id: String = "demo") =
        Config(Account("https://example.invalid:8443/$path", "writer", "fake-write"), id,
            Scope(false, false, false), null, false, false, false)

    @Test fun exactMappingOnly() {
        for (path in listOf("prefix/dav", "prefix/dav/"))
            assertEquals("https://example.invalid:8443/prefix/", PairingSource.project(config(path))!!.site)
        for (path in listOf("custom", "dav/files", "dav//", "%64av", "../dav", "x%2fy/dav"))
            assertNull(PairingSource.project(config(path))!!.site)
        assertNull(PairingSource.project(null))
        assertNull(PairingSource.project(config(id = "bad/id")))
    }

    @Test fun recheckSourceAndIndependentCredentials() {
        val config = config()
        val source = PairingSource.project(config)!!
        val site = source.site!!
        assertThrows(Problem::class.java) { source.prepare(config(), site, "reader", "fake-read") }
        assertThrows(Problem::class.java) { source.prepare(null, site, "reader", "fake-read") }
        assertThrows(Problem::class.java) { source.prepare(config, site, " WRITER ", "fake-read") }
        assertThrows(Problem::class.java) { source.prepare(config, site, "reader", "fake-write") }
        assertEquals("reader", source.prepare(config, site, "reader", "fake-read").username)
    }

    @Test fun optionalCameraAndOneFrameOnly() {
        assertEquals(ScanAction.NO_CAMERA, scanAction(true, false, false))
        assertEquals(ScanAction.REQUEST, scanAction(true, true, false))
        assertEquals(ScanAction.DENIED, scanAction(true, true, false, requested = true))
        assertEquals(ScanAction.SCAN, scanAction(true, true, true))
        assertEquals(ScanAction.MISSING, scanAction(false, true, true))
        var closed = 0
        var failures = 0
        val gate = ScanGate { closed++ }
        repeat(3) { gate.accept("invalid", { failures++ }) { fail() } }
        gate.close()
        assertEquals(1, failures)
        assertEquals(1, closed)
        val cancelled = ScanGate { closed++ }
        cancelled.close()
        cancelled.accept("late", { fail() }) { fail() }
        assertEquals(2, closed)
    }

    @Test fun ioProjectionDistinguishesMissingAndReadFailure() = runBlocking<Unit> {
        val caller = Thread.currentThread()
        suspend fun load(read: () -> Config?): SourceRead {
            val result = CompletableDeferred<SourceRead>()
            ScanLoader {
                assertNotSame(caller, Thread.currentThread())
                read()
            }.start(this) {
                assertSame(caller, Thread.currentThread())
                result.complete(it)
            }
            return withTimeout(5000) { result.await() }
        }
        assertSame(SourceRead.Missing, load { null })
        assertSame(SourceRead.Failed, load { throw java.security.KeyStoreException("synthetic") })
        assertEquals("demo", (load { config() } as SourceRead.Available).source.library)
    }

    @Test fun duplicateAndCancelledReadsCannotStartCameraOrPermission() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val loader = ScanLoader {
            if (calls.incrementAndGet() == 1) {
                started.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
            }
            config()
        }
        loader.start(this) { fail("已撤销的回调") }
        withTimeout(5000) { started.await() }
        loader.start(this) { fail("重复点击") }
        loader.cancel()
        val next = CompletableDeferred<SourceRead>()
        loader.start(this) { next.complete(it) }
        release.countDown()
        assertTrue(withTimeout(5000) { next.await() } is SourceRead.Available)
        assertEquals(2, calls.get())
    }
}
