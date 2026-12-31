package ru.ozero.singboxsubscription.parser

import org.json.JSONObject
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxfmt.ModernTlsBean
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.StandardV2RayBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.V2RayFmt
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.VMessBean
import ru.ozero.singboxfmt.canonicalBeanOrThrow
import ru.ozero.singboxfmt.hasRequiredOutboundCredentials
import ru.ozero.singboxfmt.hasSupportedModernOptions
import ru.ozero.singboxfmt.normalizeSingboxTransport

object RawShareLinksParser {
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65_535

    fun parse(text: String, onRejectedModern: () -> Unit = {}): List<AbstractBean> {
        val content = text.removePrefix("\uFEFF")
        if (EnterpriseVpnParser.matches(content)) return listOfNotNull(EnterpriseVpnParser.parse(content))
        LocalProxyBean.fromJson(content)?.let { return listOf(it) }
        return parseStandardProfiles(content, onRejectedModern)
    }

    fun parseSubscription(text: String, onRejectedModern: () -> Unit = {}): List<AbstractBean> {
        val content = text.removePrefix("\uFEFF")
        if (EnterpriseVpnParser.matches(content)) return emptyList()
        val isLocalProxyDocument = runCatching {
            content.length <= 128 * 1024 && JSONObject(content).optString("type") in setOf("tor", "psiphon")
        }.getOrDefault(false)
        if (isLocalProxyDocument) return emptyList()
        return parseStandardProfiles(content, onRejectedModern)
    }

    private fun parseStandardProfiles(text: String, onRejectedModern: () -> Unit): List<AbstractBean> {
        val links = parseShareLinks(text, onRejectedModern)
        return links.ifEmpty { parseSingboxJson(text, onRejectedModern) }
            .ifEmpty { ClashYamlParser.parse(text, onRejectedModern) }
            .map { it.canonicalBeanOrThrow() }
    }

    private fun parseShareLinks(text: String, onRejectedModern: () -> Unit): List<AbstractBean> {
        val tokens = text.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .flatMap(ShareLinkExtractor::extract)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val result = mutableListOf<AbstractBean>()
        for (token in tokens) {
            val modern = isModernShareLink(token)
            val bean = parseShareLink(token, modern)
            if (modern && bean == null) onRejectedModern()
            if (bean != null) result.add(bean.canonicalBeanOrThrow())
        }
        return result
    }

    private fun isModernShareLink(token: String): Boolean =
        token.startsWith("hy2://") ||
            token.startsWith("hysteria2://") ||
            token.startsWith("tuic://") ||
            token.startsWith("anytls://")

    private fun parseShareLink(token: String, modern: Boolean): AbstractBean? = runCatching {
        when {
            modern -> ModernProtocolParser.uri(token)
            token.startsWith("vless://") -> V2RayFmt.parseVLESS(token)
            token.startsWith("vmess://") -> V2RayFmt.parseVMess(token)
            token.startsWith("trojan://") -> V2RayFmt.parseTrojan(token)
            token.startsWith("ss://") -> V2RayFmt.parseShadowsocks(token)
            else -> null
        }
    }.getOrNull()?.takeIf { it.hasValidPort() && (it !is ModernTlsBean || it.hasSupportedModernOptions()) }

    private fun parseSingboxJson(text: String, onRejectedModern: () -> Unit): List<AbstractBean> = runCatching {
        val root = JSONObject(text)
        val outbounds = root.optJSONArray("outbounds") ?: return@runCatching emptyList()
        buildList {
            for (i in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(i) ?: continue
                val modern = outbound.optString("type") in setOf("hysteria2", "tuic", "anytls")
                val bean = runCatching { parseOutbound(outbound) }.getOrNull()
                if (modern && bean == null) onRejectedModern()
                if (bean != null) add(bean)
            }
        }
    }.getOrDefault(emptyList())

    private fun parseOutbound(outbound: JSONObject): AbstractBean? =
        when (outbound.optString("type")) {
            "hysteria2", "tuic", "anytls" -> requireNotNull(ModernProtocolParser.json(outbound))
            "vless" -> VLESSBean().apply {
                applyCommon(outbound)
                uuid = outbound.optString("uuid")
                flow = outbound.optString("flow")
                packetEncoding = outbound.optString("packet_encoding", packetEncoding)
                mux = outbound.optJSONObject("multiplex")?.optBoolean("enabled", false) ?: mux
                applyTransport(this, outbound)
                applyTls(this, outbound)
            }
            "vmess" -> VMessBean().apply {
                applyCommon(outbound)
                uuid = outbound.optString("uuid")
                alterId = outbound.optInt("alter_id", 0)
                encryption = outbound.optString("security", encryption)
                packetEncoding = outbound.optString("packet_encoding", packetEncoding)
                mux = outbound.optJSONObject("multiplex")?.optBoolean("enabled", false) ?: mux
                applyTransport(this, outbound)
                applyTls(this, outbound)
            }
            "trojan" -> TrojanBean().apply {
                applyCommon(outbound)
                password = outbound.optString("password")
                applyTransport(this, outbound)
                applyTls(this, outbound)
            }
            "shadowsocks" -> ShadowsocksBean().apply {
                applyCommon(outbound)
                method = outbound.optString("method", method)
                password = outbound.optString("password")
                plugin = outbound.optString("plugin")
                pluginOpts = outbound.optString("plugin_opts")
            }
            else -> null
        }?.takeIf {
            outbound.has("server") &&
                (outbound.has("server_port") || outbound.has("server_ports")) &&
                it.serverAddress.isNotBlank() &&
                it.hasValidPort() &&
                it.hasRequiredOutboundCredentials() &&
                (it !is ModernTlsBean || it.hasSupportedModernOptions())
        }

    private fun AbstractBean.hasValidPort(): Boolean = serverPort in MIN_PORT..MAX_PORT

    private fun AbstractBean.applyCommon(outbound: JSONObject) {
        name = outbound.optString("tag")
        serverAddress = outbound.optString("server", serverAddress)
        serverPort = outbound.optInt("server_port", serverPort)
    }

    private fun applyTransport(bean: StandardV2RayBean, outbound: JSONObject) {
        val network = outbound.optString("network", bean.type)
        bean.rawTransportType = network
        bean.type = normalizeSingboxTransport(network)
        val transport = outbound.optJSONObject("transport") ?: return
        val transportType = transport.optString("type", bean.type)
        bean.rawTransportType = transportType
        bean.type = normalizeSingboxTransport(transportType)
        bean.path = transport.optString("path", bean.path)
        bean.host = transport.hostString(bean.host)
        transport.optJSONObject("headers")
            ?.hostHeader()
            ?.takeIf { it.isNotBlank() }
            ?.let { bean.host = it }
        bean.grpcServiceName = transport.optString("service_name", bean.grpcServiceName)
        bean.maxEarlyData = transport.optInt("max_early_data", bean.maxEarlyData)
        bean.earlyDataHeaderName = transport.optString("early_data_header_name", bean.earlyDataHeaderName)
    }

    private fun JSONObject.hostString(default: String): String {
        val value = opt("host") ?: return default
        if (value is org.json.JSONArray) {
            return buildList {
                for (i in 0 until value.length()) {
                    value.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                }
            }.joinToString(",")
        }
        return value.toString()
    }

    private fun JSONObject.hostHeader(): String = optString("Host").ifBlank { optString("host") }

    private fun applyTls(bean: StandardV2RayBean, outbound: JSONObject) {
        val tls = outbound.optJSONObject("tls") ?: return
        if (!tls.optBoolean("enabled", false)) return
        val reality = tls.optJSONObject("reality")?.takeIf { it.optBoolean("enabled", false) }
        bean.security = if (reality != null) "reality" else "tls"
        bean.sni = tls.optString("server_name", bean.sni)
        bean.alpn = tls.optJSONArray("alpn")?.let { alpn ->
            buildList {
                for (i in 0 until alpn.length()) {
                    alpn.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                }
            }.joinToString(",")
        }.orEmpty()
        bean.allowInsecure = tls.optBoolean("insecure", bean.allowInsecure)
        bean.pinnedPeerCertificatePublicKeySha256 = tls.optString(
            "certificate_public_key_sha256",
            bean.pinnedPeerCertificatePublicKeySha256,
        )
        val fingerprint = tls.optJSONObject("utls")?.optString("fingerprint").orEmpty()
        bean.utlsFingerprint = fingerprint
        if (reality != null) {
            bean.realityPublicKey = reality.optString("public_key")
            bean.realityShortId = reality.optString("short_id")
            bean.realityFingerprint = fingerprint.ifEmpty { bean.realityFingerprint }
        }
    }
}

private object ShareLinkExtractor {
    fun extract(line: String): List<String> {
        val starts = SHARE_LINK_START.findAll(line)
            .map { match -> match.range.first + match.value.indexOfFirst { !it.isWhitespace() } }
            .toList()
        if (starts.isEmpty()) return emptyList()
        return starts.mapIndexed { index, start ->
            val limit = starts.getOrNull(index + 1)?.let { next ->
                line.lastIndexOf(' ', next - 1).takeIf { it >= start } ?: next
            } ?: line.length
            val end = linkTokenEnd(line, start, limit)
            line.substring(start, end).trim()
        }
    }

    private val SHARE_LINK_START = Regex("""(?:^|\s)(?:vless|vmess|trojan|ss|hy2|hysteria2|tuic|anytls)://""")

    private fun linkTokenEnd(line: String, start: Int, limit: Int): Int {
        var inFragment = false
        for (index in start until limit) {
            val char = line[index]
            if (char == '#') inFragment = true
            if (!inFragment && char.isWhitespace()) return index
        }
        return limit
    }
}
