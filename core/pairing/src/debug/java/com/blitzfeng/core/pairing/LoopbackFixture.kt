package com.blitzfeng.core.pairing

import android.os.SystemClock

/** 仅供 Debug 隔离测试。光学替身中的私网地址永远不会用于建立连接。 */
object LoopbackFixture {
    private val local = Lan("127.0.0.1", 8, "lo")
    private fun session() = PairingCoordinator(SystemClock::elapsedRealtime, { local },
        { _, ip -> ip == local.ip })

    fun receiver() = session().apply { listen("演示设备") }

    fun image(display: PairState.Display) = with(display.qr) {
        PairingQr.pixels(Invitation("192.168.42.1", port, ticket, pin))
    }

    fun sender(pixels: IntArray): PairingCoordinator {
        val scanned = requireNotNull(Invitation.parse(requireNotNull(PairingQr.scan(pixels))))
        return session().apply { connect(Invitation(local.ip, scanned.port, scanned.ticket, scanned.pin)) }
    }

    fun inactive() = PairState.Display(Invitation("192.168.42.1", 65535, "invalid", "invalid"),
        "演示设备（已失效）", "000000")
}
