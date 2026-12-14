package ru.ozero.desktop.engines.gfvpn

import java.util.Base64
import java.util.Locale

/** WireGuard / WARP keys: wireguard:// and wg:// links and [Interface]/[Peer] .conf text. */
object GfVpnWireGuardLinks {
    private const val RESERVED_BYTES = 3
    private const val MAX_BYTE = 255
    private const val MIN_MTU = 576
    private const val MAX_MTU = 9_000
    private val WG_KEY = Regex("[A-Za-z0-9+/]{42,43}=?")

    /** Parses WireGuard INI configuration ([Interface]/[Peer]) as produced by WARP generators. */
    fun parseConf(text: String, name: String = "WARP"): GfVpnNode {
        var section = ""
        val values = mutableMapOf<String, String>()
        text.lineSequence().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length - 1).trim().lowercase(Locale.ROOT)
            } else if ('=' in line) {
                val key = section + "." + line.substringBefore('=').trim().lowercase(Locale.ROOT)
                values.putIfAbsent(key, line.substringAfter('=').trim())
            }
        }
        val endpoint =
            values["peer.endpoint"] ?: throw IllegalArgumentException("В конфигурации WireGuard нет Endpoint")
        val (host, port) = splitHostPort(endpoint)
        val node = wireGuardNode(
            name = name,
            host = host,
            port = port,
            privateKey = values["interface.privatekey"].orEmpty(),
            publicKey = values["peer.publickey"].orEmpty(),
            addresses = values["interface.address"].orEmpty(),
            reserved = values["peer.reserved"] ?: values["interface.reserved"],
            mtu = values["interface.mtu"],
        )
        return node.copy(link = toLink(node))
    }

    /** Serializes a WireGuard node as a v2rayNG-style wireguard:// link. */
    fun toLink(node: GfVpnNode): String {
        fun enc(value: String) = java.net.URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
        val host = if (':' in node.host) "[" + node.host + "]" else node.host
        val query = buildList {
            add("publickey=" + enc(node.publicKey))
            add("address=" + enc(node.localAddresses.joinToString(",")))
            if (node.reserved.isNotEmpty()) add("reserved=" + node.reserved.joinToString(","))
            if (node.mtu > 0) add("mtu=" + node.mtu)
        }.joinToString("&")
        return "wireguard://" + enc(node.secret) + "@" + host + ":" + node.port + "?" + query + "#" + enc(node.name)
    }

    /** Builds a node from wireguard:// (v2rayNG) or wg:// (Hiddify) link parts. */
    fun fromLink(user: String, host: String, port: Int, q: Map<String, String>, name: String): GfVpnNode {
        return wireGuardNode(
            name = name.ifEmpty { "WARP" },
            host = host,
            port = port,
            privateKey = user.ifEmpty { q["privatekey"] ?: q["pk"] ?: q["private_key"].orEmpty() },
            publicKey = q["publickey"] ?: q["peer_pk"] ?: q["publicKey"] ?: q["peer_public_key"].orEmpty(),
            addresses = q["address"] ?: q["local_address"] ?: q["ip"].orEmpty(),
            reserved = q["reserved"],
            mtu = q["mtu"],
        )
    }

    private fun wireGuardNode(
        name: String,
        host: String,
        port: Int,
        privateKey: String,
        publicKey: String,
        addresses: String,
        reserved: String?,
        mtu: String?,
    ): GfVpnNode {
        require(WG_KEY.matches(privateKey)) { "Некорректный приватный ключ WireGuard" }
        require(WG_KEY.matches(publicKey)) { "Некорректный публичный ключ пира WireGuard" }
        val local = GfVpnShareLinks.splitList(addresses).map {
            if ('/' in it) {
                it
            } else if (':' in it) {
                "$it/128"
            } else {
                "$it/32"
            }
        }
        require(local.isNotEmpty() && local.all(::isCidr)) { "Не указаны адреса интерфейса WireGuard" }
        val mtuValue = mtu?.trim()?.takeIf(String::isNotEmpty)?.toIntOrNull() ?: 0
        require(mtuValue == 0 || mtuValue in MIN_MTU..MAX_MTU) { "Некорректный MTU WireGuard" }
        return GfVpnNode(
            protocol = GfVpnProtocol.WIREGUARD,
            name = GfVpnShareLinks.cleanName(name),
            host = host,
            port = port,
            secret = privateKey,
            publicKey = publicKey,
            localAddresses = local,
            reserved = parseReserved(reserved),
            mtu = mtuValue,
        )
    }

    internal fun parseReserved(value: String?): List<Int> {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        val parts = raw.split(',').map(String::trim)
        val numbers = parts.map(String::toIntOrNull)
        if (parts.size == RESERVED_BYTES && numbers.all { it != null && it in 0..MAX_BYTE }) {
            return numbers.filterNotNull()
        }
        val bytes = runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
        require(bytes != null && bytes.size == RESERVED_BYTES) { "Некорректное поле reserved WireGuard" }
        return bytes.map { it.toInt() and MAX_BYTE }
    }

    private fun isCidr(value: String): Boolean {
        val address = value.substringBefore('/')
        val prefix = value.substringAfter('/').toIntOrNull() ?: return false
        val v6 = ':' in address
        return GfVpnShareLinks.HOST.matches(address) &&
            prefix in 0..(if (v6) 128 else 32) &&
            (v6 || address.split('.').let { o -> o.size == 4 && o.all { (it.toIntOrNull() ?: -1) in 0..MAX_BYTE } })
    }

    private fun splitHostPort(value: String): Pair<String, Int> {
        val trimmed = value.trim()
        val host: String
        val portText: String
        if (trimmed.startsWith("[")) {
            host = trimmed.substring(1).substringBefore(']')
            portText = trimmed.substringAfter("]:", "")
        } else {
            host = trimmed.substringBeforeLast(':')
            portText = trimmed.substringAfterLast(':', "")
        }
        require(GfVpnShareLinks.HOST.matches(host)) { "Некорректный адрес сервера" }
        val port = portText.toIntOrNull() ?: throw IllegalArgumentException("Некорректный порт")
        require(port in 1..GfVpnNode.MAX_PORT) { "Некорректный порт" }
        return host to port
    }
}
