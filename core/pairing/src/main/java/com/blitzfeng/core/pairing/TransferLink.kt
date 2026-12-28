package com.blitzfeng.core.pairing

import android.content.Context
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import javax.net.ssl.SSLSocket

private const val PREFIX = "blitz-transfer/1:"

class TransferInvitation internal constructor(internal val value: Invitation) {
    fun pixels() = PairingQr.pixels(PREFIX + value.encode())

    companion object {
        fun parse(raw: String): TransferInvitation? {
            if (!raw.startsWith(PREFIX)) return null
            return Invitation.parse(raw.removePrefix(PREFIX))?.let(::TransferInvitation)
        }
    }
}

class NoLocalNetwork : Exception()

/** 一次性监听或连接。阻塞操作由调用方放在 IO 线程，关闭原始套接字可打断读写。 */
class TransferLink internal constructor(
    private val route: (String?) -> Lan?,
    private val accepts: (Lan, String) -> Boolean,
) : Closeable {
    constructor(context: Context) : this({ localLan(context.applicationContext, it) }, Lan::direct)

    private var closed = false
    private var server: ServerSocket? = null
    private var socket: Socket? = null

    @Synchronized private fun <T : Closeable> track(resource: T): T {
        if (closed) {
            resource.close()
            error("closed")
        }
        when (resource) {
            is ServerSocket -> server = resource
            is Socket -> socket = resource
        }
        return resource
    }

    fun listen(display: (TransferInvitation) -> Unit): SSLSocket {
        val lan = route(null) ?: throw NoLocalNetwork()
        val key = ReceiverKey(lan.ip)
        val listener = track(ServerSocket())
        listener.bind(InetSocketAddress(address(lan.ip), 0), 1)
        val qr = Invitation(lan.ip, listener.localPort, secret(), key.pin)
        val deadline = System.nanoTime() + 180_000_000_000L
        display(TransferInvitation(qr))
        listener.soTimeout = 180_000
        val raw = track(listener.accept())
        listener.close()
        check(accepts(lan, raw.inetAddress.hostAddress!!))
        raw.tcpNoDelay = true
        val ssl = key.context.secure(raw, lan.ip, false)
        val hello = DataInputStream(ssl.inputStream).readUTF()
        check(MessageDigest.isEqual((PREFIX + qr.ticket).toByteArray(), hello.toByteArray()))
        if (System.nanoTime() - deadline >= 0) throw SocketTimeoutException()
        DataOutputStream(ssl.outputStream).apply { writeUTF(PREFIX); flush() }
        ssl.soTimeout = 45_000
        return ssl
    }

    fun connect(invitation: TransferInvitation): SSLSocket {
        val qr = invitation.value
        val lan = route(qr.ip) ?: throw NoLocalNetwork()
        check(accepts(lan, qr.ip))
        val raw = track(Socket(Proxy.NO_PROXY))
        lan.bind(raw)
        raw.connect(InetSocketAddress(address(qr.ip), qr.port), 6000)
        raw.tcpNoDelay = true
        val ssl = senderContext(qr).secure(raw, qr.ip, true)
        DataOutputStream(ssl.outputStream).apply { writeUTF(PREFIX + qr.ticket); flush() }
        check(DataInputStream(ssl.inputStream).readUTF() == PREFIX)
        ssl.soTimeout = 45_000
        return ssl
    }

    @Synchronized override fun close() {
        closed = true
        runCatching { server?.close() }
        runCatching { socket?.close() }
    }
}
