package com.blitzfeng.core.pairing

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

class PairingTest {
    private val qr = Invitation("192.168.1.32", 65535, secret(), secret())
    private val data = Candidate("https://demo.invalid:8443/p/", "sample", "reader", "synthetic")
    private val clock = AtomicLong()
    private val loop = Lan("127.0.0.1", 8, "lo")
    @Volatile private var route: Lan? = loop
    private fun session(ms: Int = 5000) = PairingCoordinator(clock::get, { route },
        { _, peer -> peer == loop.ip }, ms)
    private inline fun <reified T : PairState> PairingCoordinator.await(): T =
        runBlocking { withTimeout(7000) { state.first { it is T } as T } }

    @Test fun randomBitmapsAndCameraLumaRoundTrip() {
        repeat(100) {
            val input = Invitation(qr.ip, qr.port, secret(), secret())
            val pixels = PairingQr.pixels(input)
            val y = ByteArray(pixels.size) { pixels[it].toByte() }
            val decoded = PairingQr.scan(y, PairingQr.SIZE, PairingQr.SIZE, PairingQr.SIZE)
            check(decoded == input.encode() && Invitation.parse(decoded) != null)
        }
    }

    @Test fun bitmapAndStrictQr() {
        val decoded = PairingQr.scan(PairingQr.pixels(qr))!!
        assertEquals(qr.encode(), Invitation.parse(decoded)!!.encode())
        listOf("8.8.8.8", "127.0.0.1", "10.0.00.1", "10.256.1.1", "host", "::1", "169.254.2.2")
            .forEach { assertNull(Invitation.parse(decoded.replace(qr.ip, it))) }
        listOf(decoded.replace("65535", "65536"), decoded.replace("65535", "1023"),
            decoded.replace("180}", "180.0}"), decoded.replace("1,", "2,"),
            decoded.replace("{", "{\"v\":1,"), decoded + "{}", decoded.replace(qr.ticket, "bad="),
            decoded.replace("{", "{\"extra\":true,"), decoded.padEnd(1025)).forEach {
            assertNull(Invitation.parse(it))
        }
        assertNotNull(Invitation.parse(decoded.padEnd(1024)))
    }

    @Test fun frameLimitsAndTypes() {
        fun read(bytes: ByteArray, length: Int = bytes.size): Frame {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).apply { writeInt(length); write(bytes) }
            return Frame.read(DataInputStream(out.toByteArray().inputStream()))
        }
        val ready = """{"v":1,"type":"ready"}"""
        assertSame(Frame.Ready, read(ready.padEnd(16384).toByteArray()))
        for (length in listOf(-1, 0, 1, 16385, Int.MAX_VALUE))
            assertThrows(Exception::class.java) { read(byteArrayOf(), length) }
        listOf(ready.replace("1", "\"1\""), ready.replace("1", "1.0"),
            ready.replace("1", "1,\"v\":1"), ready.replace("ready", "redirect"),
            ready.replace("ready", "\\ud800"), ready.dropLast(1) + ",\"x\":1}").forEach {
            assertThrows(Exception::class.java) { read(it.toByteArray()) }
        }
        assertThrows(Exception::class.java) { read(ready.toByteArray() + 0xff.toByte()) }
        assertFalse(data.toString().contains(data.password))
    }

    @Test fun localSubnetOnly() {
        val wifi = Lan("192.168.1.10", 24, "wlan0")
        val ap = Lan("172.16.0.1", 24, "ap0")
        assertTrue(hotspot(ap.name))
        assertFalse(hotspot("rmnet0"))
        assertFalse(hotspot("tun0"))
        assertNull(chooseLan(emptyList(), null))
        assertNull(chooseLan(listOf(wifi, ap), null))
        assertEquals(wifi, chooseLan(listOf(wifi), qr.ip))
        assertTrue(ap.direct("172.16.0.5"))
        listOf("192.168.1.255", "192.168.1.0", wifi.ip, "192.168.2.1", "8.8.8.8")
            .forEach { assertFalse(wifi.direct(it)) }
    }

    private fun paired(block: (PairingCoordinator, PairingCoordinator) -> Unit) {
        session().use { receiver ->
            receiver.listen("示例设备")
            val display = receiver.await<PairState.Display>()
            session().use { sender ->
                sender.connect(display.qr)
                val check = sender.await<PairState.Check>()
                assertEquals(display.code, check.code)
                sender.submit(data)
                assertTrue(receiver.await<PairState.Check>().device == check.device)
                receiver.allow()
                runBlocking { withTimeout(3000) { sender.state.first { it is PairState.Check && it.ready } } }
                sender.submit(data)
                sender.submit(data)
                assertEquals(data.site, receiver.await<PairState.Review>().candidate.site)
                assertEquals(data.username, receiver.verify()!!.username)
                assertNull(receiver.verify())
                block(receiver, sender)
            }
        }
    }

    @Test fun oneCommitAndAcknowledgement() = paired { r, s ->
        clock.set(179999)
        assertTrue(r.beginCommit())
        assertFalse(r.beginCommit())
        r.finish(Outcome.SAVED)
        assertEquals(Outcome.SAVED.hint, s.await<PairState.End>().message)
    }

    @Test fun expiryBlocksCommit() = paired { r, s ->
        clock.set(180000)
        assertFalse(r.beginCommit())
        assertEquals(Outcome.EXPIRED.hint, r.await<PairState.End>().message)
        assertEquals(UNKNOWN, s.await<PairState.End>().message)
    }

    @Test fun lostResultDoesNotUndoCommit() = paired { r, s ->
        assertTrue(r.beginCommit())
        s.close()
        assertEquals(UNKNOWN, s.await<PairState.End>().message)
        r.finish(Outcome.SAVED)
        assertEquals(Outcome.SAVED.hint, r.await<PairState.End>().message)
    }

    @Test fun disconnectAndNetworkChange() = paired { r, s ->
        route = null
        r.await<PairState.End>()
        assertFalse(r.beginCommit())
        assertEquals(UNKNOWN, s.await<PairState.End>().message)
    }

    @Test fun rejectWrongPinIpAndTicket() {
        repeat(3) { variant ->
            session().use { receiver ->
                receiver.listen("test")
                val q = receiver.await<PairState.Display>().qr
                val bad = Invitation(if (variant == 0) "127.0.0.2" else q.ip, q.port,
                    if (variant == 1) secret() else q.ticket, if (variant == 2) secret() else q.pin)
                Socket(q.ip, q.port).use { raw ->
                    if (variant == 1) {
                        val ssl = senderContext(bad).secure(raw, bad.ip, true)
                        Frame.Hello(bad.ticket).write(DataOutputStream(ssl.outputStream))
                    } else assertThrows(Exception::class.java) { senderContext(bad).secure(raw, bad.ip, true) }
                }
                receiver.await<PairState.End>()
            }
        }
    }

    @Test fun emptyHandshakeTimesOut() {
        session(400).use { r ->
            r.listen("test")
            val q = r.await<PairState.Display>().qr
            Socket(q.ip, q.port).use { r.await<PairState.End>() }
        }
    }

    @Test fun oldAndConcurrentScansCannotReplacePeer() {
        session().use { r ->
            r.listen("test")
            val first = r.await<PairState.Display>().qr
            session().use { s ->
                s.connect(first)
                s.await<PairState.Check>()
                session().use { other ->
                    other.connect(first)
                    other.await<PairState.End>()
                }
                r.close()
                s.await<PairState.End>()
                assertNull(r.verify())
            }
            session().use { next ->
                next.listen("test")
                val fresh = next.await<PairState.Display>().qr
                assertNotEquals(first.pin, fresh.pin)
                assertNotEquals(first.ticket, fresh.ticket)
            }
        }
    }

    @Test fun earlyConfigAndTruncatedHelloTerminateTls() {
        for (early in listOf(true, false)) session().use { r ->
            r.listen("test")
            val q = r.await<PairState.Display>().qr
            Socket(q.ip, q.port).use { raw ->
                val ssl = senderContext(q).secure(raw, q.ip, true)
                val out = DataOutputStream(ssl.outputStream)
                if (early) {
                    Frame.Hello(q.ticket).write(out)
                    assertTrue(Frame.read(DataInputStream(ssl.inputStream)) is Frame.Peer)
                    Frame.Config(data).write(out)
                } else {
                    out.writeInt(50)
                    out.writeByte(123)
                    out.close()
                }
                r.await<PairState.End>()
                assertNull(r.verify())
            }
        }
    }

    @Test fun rejectionRevokesLateCallbacks() = paired { r, s ->
        r.close()
        assertFalse(r.beginCommit())
        r.finish(Outcome.SAVED)
        assertEquals(Outcome.REJECTED.hint, r.await<PairState.End>().message)
        assertEquals(UNKNOWN, s.await<PairState.End>().message)
    }

    @Test fun storageFailureIsDefinitive() = paired { r, s ->
        assertTrue(r.beginCommit())
        r.finish(Outcome.STORAGE)
        assertEquals(Outcome.STORAGE.hint, s.await<PairState.End>().message)
    }

    @Test fun localInvalidInputDoesNotConsumeReadyOrWriteBeforeCorrection() {
        fun candidate(password: String) = Candidate(data.site, data.libraryId, data.username, password)
        val sample = ByteArrayOutputStream()
        Frame.Config(candidate("a")).write(DataOutputStream(sample))
        val limit = 16384 - (sample.size() - 4 - 1)
        session().use { receiver ->
            receiver.listen("示例设备")
            val display = receiver.await<PairState.Display>()
            session().use { sender ->
                sender.connect(display.qr)
                sender.await<PairState.Check>()
                receiver.await<PairState.Check>()
                clock.set(42000)
                receiver.allow()
                val waiting = receiver.await<PairState.Receiving>()
                assertEquals(display.device, waiting.device)
                assertTrue(display.code == waiting.code)
                receiver.allow()
                assertSame(waiting, receiver.state.value)
                assertEquals(138L, receiver.seconds)
                val ready = runBlocking { withTimeout(3000) {
                    sender.state.first { it is PairState.Check && it.ready }
                } }
                for (password in listOf("a".repeat(limit + 1), "<".repeat(3000), "中".repeat(6000), "\ud800")) {
                    assertThrows(InvalidConfigFrame::class.java) { sender.submit(candidate(password)) }
                    assertSame(ready, sender.state.value)
                    assertSame(waiting, receiver.state.value)
                }
                // 同一有序 TLS 流的第一帧必须正好是纠正后的 16384 字节正文。
                sender.submit(candidate("a".repeat(limit)))
                sender.submit(data)
                receiver.await<PairState.Review>()
                check(receiver.verify()!!.password == "a".repeat(limit))
                assertTrue(receiver.beginCommit())
                receiver.finish(Outcome.SAVED)
                assertEquals(Outcome.SAVED.hint, sender.await<PairState.End>().message)
            }
        }
    }
}
