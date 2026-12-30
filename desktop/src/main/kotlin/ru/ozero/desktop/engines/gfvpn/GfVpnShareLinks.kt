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
    internal val HOST = Regex("[A-Za-z0-9._-]{1,253}|[0-9A-Fa-f:.]{2,45}")
    private val PORT_SPEC = Regex("\\d{1,5}([-,]\\d{1,5})*")
    private val UUID = Regex("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}")
    private val NETWORKS = setOf("tcp", "raw", "ws", "grpc", "httpupgrade", "xhttp", "splithttp", "h2", "http")
    private val SECURITIES = setOf("", "none", "tls", "reality")
    private val FLOWS = setOf("", "xtls-rprx-vision", "xtls-rprx-vision-udp443")
    private val SCHEMES = setOf("vless", "vmess", "trojan", "hy2", "hysteria2", "wireguard", "wg")
    private val XHTTP_NETWORKS = GfVpnXhttp.networks

    /** Parses one share link; throws [IllegalArgumentException] with a user-safe reason. */
    fun parse(link: String): GfVpnNode = parse(link, false)

    private fun parse(link: String, forStorage: Boolean): GfVpnNode {
        val trimmed = link.trim()
        require(trimmed.length in 1..MAX_LINK_LENGTH) { "Ссылка пуста или слишком длинная" }
        val scheme = trimmed.substringBefore("://", "").lowercase(Locale.ROOT)
        require(scheme in SCHEMES) { "Неподдерживаемый тип ссылки" }
        val node = when (scheme) {
            "vmess" -> parseVmess(trimmed, forStorage)
            "vless" -> parseVless(UriParts.of(trimmed), forStorage)
            "trojan" -> parseTrojan(UriParts.of(trimmed), forStorage)
            "hy2", "hysteria2" -> parseHysteria(UriParts.of(trimmed))
            else -> {
                val uri = UriParts.of(trimmed)
                GfVpnWireGuardLinks.fromLink(uri.user, uri.host, uri.port, uri.query, uri.name)
            }
        }
        return node.copy(link = trimmed)
    }

    /**
     * Parses a subscription body or pasted text into nodes. Invalid lines are skipped so one broken
     * entry does not drop the whole subscription.
     */
    fun parseAll(text: String): List<GfVpnNode> = parseAdmitted(text) { true }

    internal fun parseAdmitted(text: String, allowed: (GfVpnNode) -> Boolean): List<GfVpnNode> =
        parseList(text, false, allowed, ::parse)

    internal fun parseForStorage(text: String, allowed: (GfVpnNode) -> Boolean = { true }): List<GfVpnNode> =
        parseList(text, true, allowed, ::parse)

    internal fun parseStorageLink(link: String): GfVpnNode = parse(link, true)

    private fun parseVless(uri: UriParts, forStorage: Boolean): GfVpnNode {
        val id = uri.user
        require(UUID.matches(id)) { "Некорректный UUID в ссылке VLESS" }
        val encryption = uri.query["encryption"].orEmpty().ifEmpty { "none" }
        require(encryption == "none") { "VLESS encryption поддерживается только «none»" }
        return streamNode(GfVpnProtocol.VLESS, uri, id, defaultSecurity = "none", forStorage = forStorage)
            .copy(encryption = encryption)
    }

    private fun parseTrojan(uri: UriParts, forStorage: Boolean): GfVpnNode {
        val password = if (uri.password.isNotEmpty()) uri.user + ":" + uri.password else uri.user
        require(password.isNotEmpty()) { "Пароль Trojan не указан" }
        return streamNode(GfVpnProtocol.TROJAN, uri, password, defaultSecurity = "tls", forStorage = forStorage)
    }

    private fun streamNode(
        protocol: GfVpnProtocol,
        uri: UriParts,
        secret: String,
        defaultSecurity: String,
        forStorage: Boolean,
    ): GfVpnNode {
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
        val parsedXhttp = if (network in XHTTP_NETWORKS) {
            GfVpnXhttp.fromQuery(q, forStorage)
        } else {
            null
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
            grpcAuthority = if (network == "grpc") q["authority"].orEmpty() else "",
            headerType = q["headerType"].orEmpty(),
            mode = q["mode"].orEmpty(),
            xhttpSettings = parsedXhttp,
            unsupportedXhttp = network in XHTTP_NETWORKS && parsedXhttp == null,
            insecure = q.requestsInsecureTls(),
            pinSha256 = q["pcs"].orEmpty(),
            verifyName = q["vcn"].orEmpty(),
        )
    }

    private fun parseVmess(link: String, forStorage: Boolean): GfVpnNode {
        val payload = link.substringAfter("://").substringBefore('#').trim()
        val decoded = decodeLinkBase64(payload, allowDamagedVmessName = true)
        if (decoded == null || !decoded.trimStart().startsWith("{")) {
            val uri = UriParts.of(link)
            require(UUID.matches(uri.user)) { "Некорректная ссылка VMess" }
            return streamNode(GfVpnProtocol.VMESS, uri, uri.user, defaultSecurity = "none", forStorage = forStorage)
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
        val parsedXhttp = if (network in XHTTP_NETWORKS) {
            GfVpnXhttp.requireStrictVmessObject(json, decoded)
            GfVpnXhttp.fromVmess(json, forStorage)
        } else {
            null
        }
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
            // v2rayNG VmessFmt uses the QR format's host field for gRPC :authority.
            grpcAuthority = if (network == "grpc") json.optString("host") else "",
            headerType = if (network == "grpc") "" else headerType,
            mode = if (network == "grpc") headerType else "",
            xhttpSettings = parsedXhttp,
            unsupportedXhttp = network in XHTTP_NETWORKS && parsedXhttp == null,
            insecure = isTrue(json.optString("skip-cert-verify")) ||
                isTrue(json.optString("allowInsecure")) ||
                isTrue(json.optString("insecure")),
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
            insecure = q.requestsInsecureTls(),
            pinSha256 = q["pinSHA256"] ?: q["pinsha256"].orEmpty(),
            obfs = obfs,
            obfsPassword = q["obfs-password"].orEmpty(),
        )
    }

    internal fun splitList(value: String?): List<String> =
        value.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)

    internal fun cleanName(value: String): String =
        value.filterNot { it.isISOControl() }.trim().take(MAX_NAME_LENGTH)

    /** Decodes standard or URL-safe base64 with or without padding into UTF-8 text, or null. */
    internal fun decodeBase64Text(value: String): String? = decodeLinkBase64(value, allowDamagedVmessName = false)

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
                val pairs = queryText.split('&').filter { '=' in it }.map { pair ->
                    percentDecode(pair.substringBefore('=')) to percentDecode(pair.substringAfter('='))
                }
                val query = pairs.toMap()
                if (link.substringBefore("://").lowercase(Locale.ROOT) in setOf("vless", "vmess", "trojan") &&
                    pairs.any { it.first == "type" && it.second.lowercase(Locale.ROOT) in XHTTP_NETWORKS }
                ) {
                    if (listOf("type", "mode", "extra").any { key -> pairs.count { it.first == key } > 1 }) {
                        throw MalformedXhttpLink("Повтор параметра XHTTP")
                    }
                    if (queryText.split('&').any { it.isNotEmpty() && '=' !in it }) {
                        throw MalformedXhttpLink("Некорректный параметр XHTTP")
                    }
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

private fun parseList(
    text: String,
    forStorage: Boolean,
    allowed: (GfVpnNode) -> Boolean,
    parse: (String, Boolean) -> GfVpnNode,
): List<GfVpnNode> {
    val body = text.trim().removePrefix("\uFEFF")
    if (body.isEmpty()) return emptyList()
    if (body.contains("[Interface]", ignoreCase = true)) {
        return listOfNotNull(runCatching { GfVpnWireGuardLinks.parseConf(body) }.getOrNull()).filter(allowed)
    }
    val decoded = if (body.contains("://")) body else GfVpnShareLinks.decodeBase64Text(body) ?: return emptyList()
    if (decoded.contains("[Interface]", ignoreCase = true)) {
        return listOfNotNull(runCatching { GfVpnWireGuardLinks.parseConf(decoded) }.getOrNull()).filter(allowed)
    }
    val nodes = decoded.lineSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
        .mapNotNull { line ->
            val result = runCatching { parse(line, forStorage) }
            if (forStorage && result.exceptionOrNull() is MalformedXhttpLink) result.getOrThrow()
            result.getOrNull()
        }
        .filter(allowed)
    return if (forStorage) {
        GfVpnXhttp.storageNodes(nodes.toList())
    } else {
        nodes.distinctBy { it.key }.take(GfVpnShareLinks.MAX_NODES).toList()
    }
}

private fun normalizeNetwork(network: String): String = when (network) {
    "raw" -> "tcp"
    "splithttp" -> "xhttp"
    "h2", "http" -> "xhttp"
    else -> network
}

private fun decodeLinkBase64(value: String, allowDamagedVmessName: Boolean): String? {
    val compact = value.filterNot(Char::isWhitespace)
    if (compact.isEmpty()) return null
    val normalized = compact.replace('-', '+').replace('_', '/').trimEnd('=')
    val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
    val bytes = runCatching { Base64.getDecoder().decode(padded) }.getOrNull() ?: return null
    val text = runCatching {
        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }.getOrNull() ?: (if (allowDamagedVmessName) recoverVmessDisplayName(bytes) else null) ?: return null
    return text.takeIf { decoded -> decoded.none { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' } }
}

private fun Map<String, String>.requestsInsecureTls(): Boolean = any { (key, value) ->
    key.lowercase(Locale.ROOT) in setOf("allowinsecure", "insecure", "skip-cert-verify") && isTrue(value)
}

private fun isTrue(value: String?): Boolean = value?.trim()?.lowercase(Locale.ROOT) in setOf("1", "true", "yes")

/** Some public VMess entries truncate a UTF-8 character in ps. Never repair routing fields. */
private fun recoverVmessDisplayName(bytes: ByteArray): String? {
    val text = String(bytes, Charsets.UTF_8)
    val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
    val label = json.remove("ps") as? String ?: return null
    val replacement = '\uFFFD'
    if (replacement !in label || replacement in json.toString()) return null
    return text
}
