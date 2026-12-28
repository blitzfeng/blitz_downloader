package com.blitzfeng.core.pairing

/** 仅供 Debug 测试，在环回接口验证与生产相同的二维码、握手和 TLS 数据流。 */
object TransferLoopback {
    private val loop = Lan("127.0.0.1", 8, "lo")

    fun link() = TransferLink({ loop }, { _, peer -> peer == loop.ip })

    fun scan(qr: TransferInvitation): TransferInvitation {
        val value = qr.value
        val sample = TransferInvitation(Invitation("192.168.31.2", value.port, value.ticket, value.pin))
        val raw = requireNotNull(PairingQr.scan(sample.pixels()))
        check(Invitation.parse(raw) == null)
        val scanned = requireNotNull(TransferInvitation.parse(raw)).value
        return TransferInvitation(Invitation(loop.ip, scanned.port, scanned.ticket, scanned.pin))
    }
}
