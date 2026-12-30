package com.blitz.core.nas

import com.google.gson.JsonObject
import com.google.gson.JsonParser

enum class NasNode(val instance: String, val address: Int) {
    PROBE("blitz-probe", 8),
    DOWNLOADER("blitz-downloader", 9),
    WATCH("blitz-watch", 10)
}

// 默认 UDP 列表去掉需要 TXT 展开的入口。显式保留 2.7.2 的 TCP 列表，避免继承 UDP 地址。
private const val COMPACT_STUN = """stun_servers = ["stun.miwifi.com","stun.chat.bilibili.com","stun.hitv.com"]
        tcp_stun_servers = ["txt:stun-tcp.easytier.cn","stun.hot-chilli.net","stun.fitauto.ru","fwa.lifesizecloud.com","global.turn.twilio.com","turn.cloudflare.com","stun.voip.blackberry.com","stun.radiojar.com"]"""

class EasyTierProfile private constructor(
    private val name: String, private val secret: String, private val peer: String,
    private val subnet: String, val target: String, private val independent: Boolean = false, private val destinationPort: Int = 5245,
    private val peerKey: String? = null
) {
    companion object {
        // 只接受现有手机模板中的身份、网段和唯一协调地址，不转交外来转发规则。
        fun parse(text: String): EasyTierProfile {
            fun field(key: String): String {
                val line = text.lineSequence().filter { it.substringBefore('=').trim() == key }.single()
                val value = line.substringAfter('=').trim()
                require(value.startsWith('"') && value.endsWith('"'))
                return value.removeSurrounding("\"")
            }
            require(text.length <= 65536)
            return checked(field("network_name"), field("network_secret"), field("uri"), field("ipv4"), false)
        }

        internal fun device(name: String, credential: String, peer: String, subnet: String, port: Int = 5245,
                            peerKey: String? = null, vpsHost: String? = null): EasyTierProfile {
            require(port == 5245 || port == 5246)
            require(Regex("[A-Za-z0-9+/]{43}=").matches(credential))
            return checked(name, credential, peer, "$subnet.8/24", true, port, peerKey, vpsHost)
        }

        private fun checked(name: String, secret: String, peer: String, ip: String, device: Boolean, port: Int = 5245,
                            peerKey: String? = null, vpsHost: String? = null): EasyTierProfile {
            val safe = Regex("[A-Za-z0-9_./+=-]{1,128}")
            require(safe.matches(name) && safe.matches(secret) && secret.length >= 16)
            if (peerKey != null) {
                // 协调仅允许已登录的 VPS 同名站点，并固定 EasyTier 安全模式公钥。
                require(device && vpsHost != null && Regex("[a-z0-9.-]{1,253}").matches(vpsHost))
                require(peer == "wss://$vpsHost/nas-coord/v1")
                require(Regex("[A-Za-z0-9+/]{43}=").matches(peerKey))
            } else {
                require(peer.matches(Regex("""udp://\d{1,3}(\.\d{1,3}){3}:11010""")))
            }
            require(ip.matches(Regex("""10\.\d{1,3}\.\d{1,3}\.\d{1,3}/24""")))
            fun validIpv4(value: String) = value.split('.').all {
                it.toIntOrNull() in 0..255 && it.toInt().toString() == it
            }
            if (peerKey == null) require(validIpv4(peer.removePrefix("udp://").substringBefore(':')))
            require(validIpv4(ip.substringBefore('/')))
            val subnet = ip.substringBeforeLast('.')
            val index = subnet.substringAfterLast('.').toInt()
            require(index in 0..254)
            return EasyTierProfile(name,secret,peer,subnet,subnet.substringBeforeLast('.') + "." + (index + 1) + ".1", device, port, peerKey)
        }
    }

    // 只保留解析通过的组网字段，丢弃原文件中的其他规则和注释。
    fun savedFields(): String {
        check(!independent)
        return """
        network_name = "$name"
        network_secret = "$secret"
        uri = "$peer"
        ipv4 = "$subnet.8/24"
    """.trimIndent()
    }

    fun config(port: Int, compact: Boolean = false, dualStack: Boolean = true, node: NasNode = NasNode.PROBE,
               address: Int = node.address, listenUdp: Boolean = true): String {
        require(port in 1..65535 && (address == node.address || address in 11..254))
        val auth = if (independent) {
            "[secure_mode]\n        enabled = true\n        local_private_key = \"$secret\""
        } else "network_secret = \"$secret\""
        return """
        instance_name = "${node.instance}"
        hostname = "${node.instance}"
        ipv4 = "$subnet.$address/24"
        dhcp = false
        listeners = ${if (listenUdp) """["udp://0.0.0.0:0"]""" else "[]"}
        ${if (compact) COMPACT_STUN else ""}
        ${if (compact && dualStack) "stun_servers_v6 = [\"txt:stun-v6.easytier.cn\"]" else ""}
        [network_identity]
        network_name = "$name"
        $auth
        [[peer]]
        uri = "$peer"
        ${peerKey?.let { "peer_public_key = \"$it\"" }.orEmpty()}
        [[port_forward]]
        bind_addr = "127.0.0.1:$port"
        dst_addr = "$target:$destinationPort"
        proto = "tcp"
        [flags]
        no_tun = true
        use_smoltcp = true
        bind_device = false
        enable_encryption = true
        enable_quic_proxy = true
        disable_upnp = true
        private_mode = true
        disable_relay_data = true
        p2p_only = true
        need_p2p = true
        enable_ipv6 = $dualStack
    """.trimIndent()
    }
}

fun JsonObject.items(key: String) = getAsJsonArray(key)?.map { it.asJsonObject }.orEmpty()
fun quic(json: String): Boolean =
    JsonParser.parseString(json).asJsonObject.items("entries").any {
        val type = it.get("transportType") ?: it.get("transport_type")
        type?.asString?.uppercase() in setOf("QUIC","2") &&
            it.get("state")?.asString?.uppercase() in setOf("CONNECTED","3")
    }

fun hasPeer(json: String) = JsonParser.parseString(json).asJsonObject
    .getAsJsonObject("map")?.entrySet().orEmpty().any { (_, info) ->
        info.asJsonObject.items("peers").any { it.items("conns").isNotEmpty() }
    }

// 只看家庭 /32 路由的直连对端，不能用协调节点、虚拟网段或本机地址判定传输协议。
fun homeConnections(json: String, target: String): List<JsonObject> {
    val root = JsonParser.parseString(json).asJsonObject
    return root.getAsJsonObject("map")?.entrySet().orEmpty().flatMap { (_, info) ->
        val node = info.asJsonObject
        val ids = node.items("routes").mapNotNull { route ->
            val destinations = route.getAsJsonArray("proxy_cidrs") ?: route.getAsJsonArray("proxyCidrs")
            if (route.get("cost")?.asInt == 1 &&
                destinations?.any { it.asString == target || it.asString == "$target/32" } == true)
                (route.get("peer_id") ?: route.get("peerId"))?.asString
            else null
        }
        node.items("peers").filter { (it.get("peer_id") ?: it.get("peerId"))?.asString in ids }
            .flatMap { it.items("conns") }
            .filterNot { (it.get("is_closed") ?: it.get("isClosed"))?.asBoolean == true }
    }
}

fun connectionFamily(conn: JsonObject): String? {
    val tunnel = conn.getAsJsonObject("tunnel") ?: return null
    for (name in listOf("resolved_remote_addr","resolvedRemoteAddr","remote_addr","remoteAddr")) {
        val field = tunnel.get(name) ?: continue
        val url = when {
            field.isJsonObject -> field.asJsonObject.get("url")?.asString
            field.isJsonPrimitive -> field.asString
            else -> null
        } ?: continue
        val host = url.substringAfter("://",url).substringBefore('/')
        if (host.startsWith("[") && host.contains("]")) {
            val ip = host.substringAfter("[").substringBefore("]")
            if (ip.startsWith("::ffff:",true)) return "IPv4"
            if (ip.contains(':')) return "IPv6"
        }
        if (host.substringBefore(':').matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) return "IPv4"
    }
    return null
}
