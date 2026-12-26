package com.blitz.downloader.cloud

import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.core.pairing.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import java.io.DataInputStream
import java.net.Socket
import java.net.ConnectException

class PairingDeviceTest {
    @Test fun sendOverLoopback() = runBlocking<Unit> {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("p81") == "true")
        val config = Config(Account("https://example.invalid:8044/proxy/dav/", "writer", "fake-write"),
            "second", Scope(false, false, false), null, false, false, false)
        val source = requireNotNull(PairingSource.project(config))
        val pixels = IntArray(PairingQr.SIZE * PairingQr.SIZE)
        withTimeout(30000) {
            while (true) {
                try {
                    Socket("127.0.0.1", 48581).use { socket ->
                        socket.soTimeout = 5000
                        val stream = DataInputStream(socket.getInputStream().buffered())
                        pixels.indices.forEach { pixels[it] = stream.readInt() }
                    }
                    break
                } catch (_: ConnectException) { delay(300) }
            }
        }
        LoopbackFixture.sender(pixels).use { link ->
            withTimeout(30000) {
                val peer = link.state.first { it is PairState.End || it is PairState.Check && it.ready }
                check(peer is PairState.Check && peer.device == "演示设备")
                link.submit(source.prepare(config, source.site!!, "reader", "fake-read"))
                val result = link.state.first { it is PairState.End } as PairState.End
                Assert.assertEquals(Outcome.SAVED.hint, result.message)
            }
        }
    }
}
