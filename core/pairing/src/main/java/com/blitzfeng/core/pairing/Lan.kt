package com.blitzfeng.core.pairing

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket

internal fun privateIp(ip: String): Boolean {
    val parts = ip.split('.')
    if (parts.size != 4 || parts.any { it.toIntOrNull() !in 0..255 || it.toInt().toString() != it }) return false
    return parts[0] == "10" || parts[0] == "172" && parts[1].toInt() in 16..31 ||
        parts[0] == "192" && parts[1] == "168"
}

internal fun address(ip: String): InetAddress =
    InetAddress.getByAddress(ip.split('.').map { it.toInt().toByte() }.toByteArray())

internal data class Lan(val ip: String, val prefix: Int, val name: String, val network: Network? = null) {
    fun bind(socket: Socket) {
        network?.bindSocket(socket)
        socket.bind(java.net.InetSocketAddress(address(ip), 0))
    }

    fun direct(peer: String): Boolean {
        if (!privateIp(peer) || ip == peer || prefix !in 8..30) return false
        fun bits(text: String) = text.split('.').fold(0) { n, octet -> (n shl 8) or octet.toInt() }
        val mask = -1 shl (32 - prefix)
        val target = bits(peer)
        return (target and mask) == (bits(ip) and mask) && (target and mask.inv()) !in setOf(0, mask.inv())
    }
}

internal fun chooseLan(routes: List<Lan>, peer: String?): Lan? =
    routes.filter { privateIp(it.ip) && it.prefix in 8..30 && (peer == null || it.direct(peer)) }.singleOrNull()

internal fun hotspot(name: String) = name.matches(Regex("(wlan|ap|softap|swlan)[0-9]+"))

// 共享热点的下行接口通常没有对应的 Network，不能把默认蜂窝网络当成热点。
@Suppress("DEPRECATION")
internal fun localLan(context: Context, peer: String?): Lan? {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val routes = mutableListOf<Lan>()
    val known = mutableSetOf<String>()
    for (network in manager.allNetworks) {
        val link = manager.getLinkProperties(network) ?: continue
        val name = link.interfaceName ?: continue
        known += name
        val caps = manager.getNetworkCapabilities(network) ?: continue
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
        for (entry in link.linkAddresses) {
            if (entry.address is Inet4Address && link.routes.any {
                it.gateway?.isAnyLocalAddress != false && it.destination.prefixLength == entry.prefixLength && it.matches(entry.address)
            }) routes += Lan(entry.address.hostAddress!!, entry.prefixLength, name, network)
        }
    }
    for (device in NetworkInterface.getNetworkInterfaces().toList()) {
        if (device.name in known || !hotspot(device.name) || !device.isUp || device.isPointToPoint) continue
        for (entry in device.interfaceAddresses) {
            if (entry.address is Inet4Address) routes += Lan(entry.address.hostAddress!!,
                entry.networkPrefixLength.toInt(), device.name)
        }
    }
    return chooseLan(routes, peer)
}
