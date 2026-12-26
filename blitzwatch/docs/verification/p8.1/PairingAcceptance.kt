package com.blitzfeng.core.pairing

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Test

class PairingAcceptance {
    // 仅在本机回环传递匿名合成值。按实际序列化长度校准，含转义字符和多字节字符。
    @Test fun recoverBeforeSending() = runBlocking<Unit> {
        val route = Lan("127.0.0.1", 8, "lo")
        fun endpoint() = PairingCoordinator({ System.nanoTime() / 1_000_000 }, { route }, { _, ip -> ip == route.ip })
        fun candidate(secret: String) = Candidate("https://example.invalid/", "sample", "reader", secret)
        val start = "测<&".repeat(800)
        val out = ByteArrayOutputStream()
        Frame.Config(candidate(start)).write(DataOutputStream(out))
        val limit = start + "x".repeat(16384 - (out.size() - 4))
        withTimeout(15000) {
            endpoint().use { receiver ->
                endpoint().use { sender ->
                    receiver.listen("合成设备")
                    val qr = (receiver.state.first { it is PairState.Display } as PairState.Display).qr
                    sender.connect(qr)
                    receiver.state.first { it is PairState.Check }
                    receiver.allow()
                    sender.state.first { it is PairState.Check && it.ready }
                    repeat(2) {
                        runCatching { sender.submit(candidate(limit + "x")) }
                        delay(250)
                        check(sender.state.value is PairState.Check) { "本地超限应保留确认状态" }
                        check(receiver.state.value !is PairState.Review && receiver.state.value !is PairState.End)
                    }
                    sender.submit(candidate(limit))
                    receiver.state.first { it is PairState.Review }
                    check(receiver.verify()?.password == limit)
                    check(receiver.beginCommit())
                    receiver.finish(Outcome.SAVED)
                    check((sender.state.first { it is PairState.End } as PairState.End).message == Outcome.SAVED.hint)
                }
            }
        }
    }
}
