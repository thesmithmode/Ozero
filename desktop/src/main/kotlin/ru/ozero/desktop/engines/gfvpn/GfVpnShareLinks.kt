package ru.ozero.desktop.engines.gfvpn

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale
import org.json.JSONException
import org.json.JSONObject

/**
 * Parses the public share-link formats used by v2rayNG, Hiddify, Nekobox and v2ray subscriptions:
 * vless://, vmess:// (base64 JSON), trojan://, hy2:// / hysteria2://, wireguard:// / wg:// and
 * WireGuard .conf text such as WARP generator output. Subscriptions are plain or base64 link lists.
 */
object GfVpnShareLinks {
    const val MAX_LINK_LENGTH: Int = 8 * 1024
    const val MAX_NODES: Int = 1_024
    private const val MAX_NAME_LENGTH = 128
    private const val RESERVED_BYTES = 3
    private const val MAX_BYTE = 255
    private const val MIN_MTU = 576
    private const val MAX_MTU = 9_000
    private val HOST = Regex("[A-Za-z0-9._-]{1,253}|[0-9A-Fa-f:.]{2,45}")
    private val PORT_SPEC = Regex("\\d{1,5}([-,]\\d{1,5})*")
    private val UUID = Regex("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}")
    private val WG_KEY = Regex("[A-Za-z0-9+/]{42,43}=?")
    private val NETWORKS = setOf("tcp", "raw", "ws", "grpc", "httpupgrade", "xhttp", "splithttp", "h2", "http")
    private val SECURITIES = setOf("", "none", "tls", "reality")
    private val FLOWS = setOf("", "xtls-rprx-vision", "xtls-rprx-vision-udp443")
    private val SCHEMES = setOf("vless", "vmess", "trojan", "hy2", "hysteria2", "wireguard", "wg")

    /** Parses one share link; throws [IllegalArgumentException] with a user-safe reason. */
    fun parse(link: String): GfVpnNode {
        val trimmed = link.trim()
        require(trimmed.length in 1..MAX_LINK_LENGTH) { "Ссылка пуста или слишком длинная" }
        val scheme = trimmed.substringBefore("://", "").lowercase(Locale.ROOT)
        require(scheme in SCHEMES) { "Неподдерживаемый тип ссылки" }
        return when (scheme) {
            "vmess" -> parseVmess(trimmed)
            "vless" -> parseVless(UriParts.of(trimmed))
            "trojan" -> parseTrojan(UriParts.of(trimmed))
            "hy2", "hysteria2" -> parseHysteria(UriParts.of(trimmed))
            else -> parseWireGuardLink(UriParts.of(trimmed))
        }
    }

    /**
     * Parses a subscription body or pasted text into nodes. Invalid lines are skipped so one broken
     * entry does not drop the whole subscription.
     */
    fun parseAll(text: String): List<GfVpnNode> {
        val body = text.trim().removePrefix("\uFEFF")
        if (body.isEmpty()) return emptyList()
        if (body.contains("[Interface]", ignoreCase = true)) {
            return listOfNotNull(runCatching { parseWireGuardConf(body) }.getOrNull())
        }
        val decoded = if (body.contains("://")) body else decodeBase64Text(body) ?: return emptyList()
        if (decoded.contains("[Interface]", ignoreCase = true)) {
            return listOfNotNull(runCatching { parseWireGuardConf(decoded) }.getOrNull())
        }
        return decoded.lineSequence()
            .map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .mapNotNull { line -> runCatching { parse(line) }.getOrNull() }
            .distinctBy(GfVpnNode::key)
            .take(MAX_NODES)
            .toList()
    }

    /** Parses WireGuard INI configuration ([Interface]/[Peer]) as produced by WARP generators. */
    fun parseWireGuardConf(text: String, name: String = "WARP"): GfVpnNode {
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
        return wireGuardNode(
            name = name,
            host = host,
            port = port,
            privateKey = values["interface.privatekey"].orEmpty(),
            publicKey = values["peer.publickey"].orEmpty(),
            addresses = values["interface.address"].orEmpty(),
            reserved = values["peer.reserved"] ?: values["interface.reserved"],
            mtu = values["interface.mtu"],
        )
    }

    private fun parseVless(uri: UriParts): GfVpnNode {
        val id = uri.user
        require(UUID.matches(id)) { "Некорректный UUID в ссылке VLESS" }
        val encryption = uri.query["encryption"].orEmpty().ifEmpty { "none" }
        require(encryption == "none") { "VLESS encryption поддерживается только «none»" }
        return streamNode(GfVpnProtocol.VLESS, uri, id, defaultSecurity = "none").copy(encryption = encryption)
    }

    private fun parseTrojan(uri: UriParts): GfVpnNode {
        val password = if (uri.password.isNotEmpty()) uri.user + ":" + uri.password else uri.user
        require(password.isNotEmpty()) { "Пароль Trojan не указан" }
        return streamNode(GfVpnProtocol.TROJAN, uri, password, defaultSecurity = "tls")
    }

    private fun streamNode(protocol: GfVpnProtocol, uri: UriParts, secret: String, defaultSecurity: String): GfVpnNode {
        val q = uri.query
        val network = q["type"].orEmpty().lowercase(Locale.ROOT).ifEmpty { "tcp" }
        require(network in NETWORKS) { "Транспорт «$network» не поддерживается" }
        val security = q["security"]?.lowercase(Locale.ROOT) ?: defaultSecurity
        require(security in SECURITIES) { "Тип защиты «$security» не поддерживается" }
        val flow = q["flow"].orEmpty()
        require(flow in FLOWS) { "Flow «$flow» не поддерживается" }
        val effectiveSecurity = security.ifEmpty { "none" }
        if (effectiveSecurity == "reality") {
            require(!q["pbk"].isNullOrEmpty()) { "В ссылке Reality нет публичного ключа (pbk)" }
        }
        return GfVpnNode(
            protocol = protocol,
            name = uri.name,
            host = uri.host,
            port = uri.port,
            secret = secret,
            flow = flow,
            network = normalizeNetwork(network),
            security = effectiveSecurity,
            sni = q["sni"] ?: q["peer"].orEmpty(),
            fingerprint = q["fp"].orEmpty(),
            alpn = splitList(q["alpn"]),
            publicKey = q["pbk"].orEmpty(),
            shortId = q["sid"].orEmpty(),
            spiderX = q["spx"].orEmpty(),
            path = q["path"].orEmpty(),
            hostHeader = q["host"].orEmpty(),
            serviceName = q["serviceName"] ?: q["servicename"].orEmpty(),
            headerType = q["headerType"].orEmpty(),
            mode = q["mode"].orEmpty(),
            insecure = isTrue(q["allowInsecure"]) || isTrue(q["insecure"]),
            pinSha256 = q["pcs"].orEmpty(),
            verifyName = q["vcn"].orEmpty(),
        )
    }

    private fun parseVmess(link: String): GfVpnNode {
        val payload = link.substringAfter("://").substringBefore('#').trim()
        val decoded = decodeBase64Text(payload)
        if (decoded == null || !decoded.trimStart().startsWith("{")) {
            val uri = UriParts.of(link)
            require(UUID.matches(uri.user)) { "Некорректная ссылка VMess" }
            return streamNode(GfVpnProtocol.VMESS, uri, uri.user, defaultSecurity = "none")
                .copy(encryption = uri.query["encryption"].orEmpty().ifEmpty { "auto" })
        }
        val json = try {
            JSONObject(decoded)
        } catch (_: JSONException) {
            throw IllegalArgumentException("Некорректная ссылка VMess")
        }
        val id = json.optString("id")
        require(UUID.matches(id)) { "Некорректный UUID в ссылке VMess" }
        val host = json.optString("add").trim().removePrefix("[").removeSuffix("]")
        require(HOST.matches(host)) { "Некорректный адрес сервера" }
        val port = json.optString("port").trim().toIntOrNull() ?: throw IllegalArgumentException("Некорректный порт")
        require(port in 1..GfVpnNode.MAX_PORT) { "Некорректный порт" }
        val network = json.optString("net").lowercase(Locale.ROOT).ifEmpty { "tcp" }
        require(network in NETWORKS) { "Транспорт «$network» не поддерживается" }
        val tls = json.optString("tls").lowercase(Locale.ROOT)
        require(tls in SECURITIES) { "Тип защиты «$tls» не поддерживается" }
        val headerType = json.optString("type").takeUnless { it == "none" }.orEmpty()
        return GfVpnNode(
            protocol = GfVpnProtocol.VMESS,
            name = cleanName(json.optString("ps")),
            host = host,
            port = port,
            secret = id,
            encryption = json.optString("scy").ifEmpty { "auto" },
            alterId = json.optString("aid").trim().toIntOrNull() ?: 0,
            network = normalizeNetwork(network),
            security = tls.ifEmpty { "none" },
            sni = json.optString("sni"),
            fingerprint = json.optString("fp"),
            alpn = splitList(json.optString("alpn")),
            path = json.optString("path"),
            hostHeader = json.optString("host"),
            serviceName = if (network == "grpc") json.optString("path") else "",
            headerType = if (network == "grpc") "" else headerType,
            mode = if (network == "grpc") headerType else "",
        )
    }

    private fun parseHysteria(uri: UriParts): GfVpnNode {
        val q = uri.query
        val auth = if (uri.password.isNotEmpty()) uri.user + ":" + uri.password else uri.user
        require(auth.isNotEmpty()) { "В ссылке hysteria2 нет пароля" }
        val obfs = q["obfs"].orEmpty()
        require(obfs.isEmpty() || obfs == "salamander") { "Обфускация «$obfs» не поддерживается" }
        if (obfs.isNotEmpty()) require(!q["obfs-password"].isNullOrEmpty()) { "Не указан obfs-password" }
        return GfVpnNode(
            protocol = GfVpnProtocol.HYSTERIA2,
            name = uri.name,
            host = uri.host,
            port = uri.port,
            portSpec = q["mport"]?.takeIf { PORT_SPEC.matches(it) } ?: uri.portSpec,
            secret = auth,
            security = "tls",
            sni = q["sni"].orEmpty(),
            insecure = isTrue(q["insecure"]),
            pinSha256 = q["pinSHA256"] ?: q["pinsha256"].orEmpty(),
            obfs = obfs,
            obfsPassword = q["obfs-password"].orEmpty(),
        )
    }

    private fun parseWireGuardLink(uri: UriParts): GfVpnNode {
        val q = uri.query
        return wireGuardNode(
            name = uri.name.ifEmpty { "WARP" },
            host = uri.host,
            port = uri.port,
            privateKey = uri.user.ifEmpty { q["privatekey"] ?: q["pk"] ?: q["private_key"].orEmpty() },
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
        val local = splitList(addresses).map {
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
            name = cleanName(name),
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
        return HOST.matches(address) &&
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
        require(HOST.matches(host)) { "Некорректный адрес сервера" }
        val port = portText.toIntOrNull() ?: throw IllegalArgumentException("Некорректный порт")
        require(port in 1..GfVpnNode.MAX_PORT) { "Некорректный порт" }
        return host to port
    }

    private fun normalizeNetwork(network: String): String = when (network) {
        "raw" -> "tcp"
        "splithttp" -> "xhttp"
        "h2", "http" -> "xhttp"
        else -> network
    }

    private fun splitList(value: String?): List<String> =
        value.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)

    private fun isTrue(value: String?): Boolean = value?.lowercase(Locale.ROOT) in setOf("1", "true", "yes")

    internal fun cleanName(value: String): String =
        value.filterNot { it.isISOControl() }.trim().take(MAX_NAME_LENGTH)

    /** Decodes standard or URL-safe base64 with or without padding into UTF-8 text, or null. */
    internal fun decodeBase64Text(value: String): String? {
        val compact = value.filterNot(Char::isWhitespace)
        if (compact.isEmpty()) return null
        val normalized = compact.replace('-', '+').replace('_', '/').trimEnd('=')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        val bytes = runCatching { Base64.getDecoder().decode(padded) }.getOrNull() ?: return null
        val text = runCatching {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        }.getOrNull() ?: return null
        return text.takeIf { decoded -> decoded.none { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' } }
    }

    /** Percent-decoding that keeps '+' literal, as share-link passwords often contain it. */
    internal fun percentDecode(value: String): String {
        if ('%' !in value) return value
        val out = ByteArrayOutputStream()
        var index = 0
        while (index < value.length) {
            val char = value[index]
            val hex = if (char == '%' && index + 2 < value.length) {
                value.substring(index + 1, index + 3).toIntOrNull(16)
            } else {
                null
            }
            if (hex != null) {
                out.write(hex)
                index += 3
            } else {
                out.write(char.toString().toByteArray(Charsets.UTF_8))
                index++
            }
        }
        return out.toString(Charsets.UTF_8)
    }

    /** Tolerant share-link splitter: scheme://user[:password]@host:port[/path]?query#name. */
    private class UriParts(
        val user: String,
        val password: String,
        val host: String,
        val port: Int,
        val portSpec: String,
        val query: Map<String, String>,
        val name: String,
    ) {
        companion object {
            fun of(link: String): UriParts {
                val afterScheme = link.substringAfter("://")
                val fragment = afterScheme.substringAfter('#', "")
                val beforeFragment = afterScheme.substringBefore('#')
                val queryText = beforeFragment.substringAfter('?', "")
                val beforeQuery = beforeFragment.substringBefore('?')
                val authority = beforeQuery.substringBefore('/')
                val userInfo = authority.substringBeforeLast('@', "")
                val hostPort = authority.substringAfterLast('@')
                val host: String
                val portSpec: String
                if (hostPort.startsWith("[")) {
                    require(']' in hostPort) { "Некорректный адрес сервера" }
                    host = hostPort.substring(1).substringBefore(']')
                    portSpec = hostPort.substringAfter("]:", "")
                } else {
                    host = hostPort.substringBefore(':')
                    portSpec = hostPort.substringAfter(':', "")
                }
                require(HOST.matches(host)) { "Некорректный адрес сервера" }
                require(PORT_SPEC.matches(portSpec)) { "Некорректный порт" }
                val port = portSpec.split(',', '-').first().toInt()
                require(port in 1..GfVpnNode.MAX_PORT) { "Некорректный порт" }
                val query = queryText.split('&').filter { '=' in it }.associate { pair ->
                    percentDecode(pair.substringBefore('=')) to percentDecode(pair.substringAfter('='))
                }
                return UriParts(
                    user = percentDecode(userInfo.substringBefore(':')),
                    password = percentDecode(userInfo.substringAfter(':', "")),
                    host = host,
                    port = port,
                    portSpec = portSpec,
                    query = query,
                    name = cleanName(percentDecode(fragment)),
                )
            }
        }
    }
}
