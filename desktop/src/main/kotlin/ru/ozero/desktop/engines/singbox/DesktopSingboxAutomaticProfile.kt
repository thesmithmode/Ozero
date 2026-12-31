package ru.ozero.desktop.engines.singbox

import java.security.cert.CertificateFactory
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DESKTOP_SUBSCRIPTION_SOCKS_PORT
import ru.ozero.singboxsubscription.parser.RawShareLinksParser
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.normalizeSingboxUtlsFingerprint
import ru.ozero.singboxfmt.filterSingboxAutomaticProfilesByGroup

internal typealias DesktopSingboxCandidate = Pair<String, DesktopSubscriptionProfile>
internal typealias DesktopSingboxCandidateOrder =
    (List<DesktopSingboxCandidate>, Boolean) -> List<DesktopSingboxCandidate>

internal sealed interface DesktopSingboxAutomaticTarget {
    data class Native(val profile: SingboxDesktopProfile) : DesktopSingboxAutomaticTarget
    data class Xhttp(val profile: DesktopSubscriptionProfile) : DesktopSingboxAutomaticTarget
}

internal data class DesktopSingboxAutomaticPlan(
    val targets: List<DesktopSingboxAutomaticTarget>,
    val candidateCount: Int,
) {
    val profile: SingboxDesktopProfile
        get() = requireNotNull(targets.firstOrNull() as? DesktopSingboxAutomaticTarget.Native).profile
}

/** Pure, bounded configuration from the committed subscription cache; never fetches or probes servers. */
internal class DesktopSingboxAutomaticCatalog {
    private data class Snapshot(
        val groups: List<DesktopSubscriptionGroup>,
        val wrapperIds: List<String>,
        val ipv6Enabled: Boolean,
        val groupId: String?,
        val excludedCountries: Set<String>,
        val excludedCountriesByGroup: Map<String, Set<String>>,
        val result: Result<DesktopSingboxAutomaticPlan>,
    )

    private var snapshot: Snapshot? = null

    fun plan(
        groups: List<DesktopSubscriptionGroup>,
        wrapperIds: List<String>,
        ipv6Enabled: Boolean,
        groupId: String? = null,
        excludedCountries: Set<String> = emptySet(),
        excludedCountriesByGroup: Map<String, Set<String>> = emptyMap(),
        order: DesktopSingboxCandidateOrder? = null,
        profileFilter: ((DesktopSubscriptionProfile) -> Boolean)? = null,
    ): Result<DesktopSingboxAutomaticPlan> {
        if (order != null || profileFilter != null) {
            return runCatching {
                createDesktopSingboxAutomaticPlan(
                    groups, wrapperIds, ipv6Enabled, groupId, excludedCountries, excludedCountriesByGroup, order,
                    profileFilter,
                )
            }
        }
        snapshot?.takeIf {
            it.groups === groups &&
                it.wrapperIds == wrapperIds &&
                it.ipv6Enabled == ipv6Enabled &&
                it.groupId == groupId &&
                it.excludedCountries == excludedCountries &&
                it.excludedCountriesByGroup == excludedCountriesByGroup
        }?.let { return it.result }
        val result = runCatching {
            createDesktopSingboxAutomaticPlan(
                groups, wrapperIds, ipv6Enabled, groupId, excludedCountries, excludedCountriesByGroup,
            )
        }
        snapshot = Snapshot(
            groups, wrapperIds, ipv6Enabled, groupId, excludedCountries, excludedCountriesByGroup, result,
        )
        return result
    }
}

internal fun createDesktopSingboxAutomaticPlan(
    groups: List<DesktopSubscriptionGroup>,
    wrapperIds: List<String>,
    ipv6Enabled: Boolean,
    groupId: String? = null,
    excludedCountries: Set<String> = emptySet(),
    excludedCountriesByGroup: Map<String, Set<String>> = emptyMap(),
    order: DesktopSingboxCandidateOrder? = null,
    profileFilter: ((DesktopSubscriptionProfile) -> Boolean)? = null,
): DesktopSingboxAutomaticPlan {
    val profiles = groups.sortedBy(DesktopSubscriptionGroup::userOrder)
        .flatMap(DesktopSubscriptionGroup::profiles)
    val byId = profiles.associateBy(DesktopSubscriptionProfile::id)
    val wrapperOutbounds = wrapperIds.map { id ->
        val profile = requireNotNull(byId[id]) { "Один из узлов цепочки sing-box недоступен." }
        require(profile.importedXhttpJson == null)
        cachedAutomaticOutbound(profile, ipv6Enabled)
    }
    val wrapperKeys = wrapperOutbounds.map(JSONObject::toString).toSet()
    require(wrapperKeys.size == wrapperOutbounds.size) { "Цепочка sing-box содержит повторяющиеся узлы." }
    val wrappers = wrapperOutbounds.mapIndexed { index, outbound ->
        outbound.tagged("ozero-chain-$index", index).toString()
    }
    val budgets = ConfigBuilder.cachedAutoProxyCandidateBudgets(wrappers, DESKTOP_SUBSCRIPTION_SOCKS_PORT, ipv6Enabled)
    require(budgets[1] > 0) { "Цепочка sing-box слишком велика для автоматического выбора." }
    val eligible = groups.sortedBy(DesktopSubscriptionGroup::userOrder)
        .flatMap { group -> group.profiles.map { group.id to it } }
    val exclusions = if (excludedCountries.isEmpty()) {
        excludedCountriesByGroup
    } else {
        val fallbackGroups = if (groupId == null) groups.map { it.id } else listOf(groupId)
        fallbackGroups.associateWith { excludedCountries } + excludedCountriesByGroup
    }
    val filtered = filterSingboxAutomaticProfilesByGroup(
        eligible, groupId, exclusions, Int.MAX_VALUE, { it.first }, { it.second.name },
    ).filter { profileFilter?.invoke(it.second) != false }
    val ordered = order?.invoke(filtered, ipv6Enabled) ?: filtered
    val builder = DesktopSingboxAutomaticTargetBuilder(wrapperIds, wrapperKeys, wrappers, budgets, ipv6Enabled)
    val (targets, count) = builder.build(ordered).let {
        if (it.first.isEmpty() && ordered.size < filtered.size) builder.build(filtered) else it
    }
    require(targets.isNotEmpty()) { "Нет доступных серверов подписок для авто-выбора sing-box." }
    return DesktopSingboxAutomaticPlan(targets, count)
}

internal fun boundedAutomaticCandidates(
    profiles: List<DesktopSubscriptionProfile>,
    wrapperIds: List<String>,
    wrapperKeys: Set<String>,
    wrapperCount: Int,
    budgets: LongArray,
    ipv6Enabled: Boolean,
    seen: MutableSet<String>,
    limit: Int,
): List<String> {
    val admitted = profiles.asSequence()
        .filterNot { it.id in wrapperIds }
        .mapNotNull { runCatching { cachedAutomaticOutbound(it, ipv6Enabled) }.getOrNull() }
    val result = mutableListOf<String>()
    var bytes = 0L
    // A large optional server must not evict smaller healthy servers later in
    // the saved catalogue. Account for exact native JSON including its UTF-8 encoding.
    for (candidate in admitted) {
        val key = candidate.toString()
        if (key in wrapperKeys || key in seen) continue
        val json = candidate.tagged("proxy-${result.size}", wrapperCount).toString()
        val nextBytes = bytes + json.toByteArray(Charsets.UTF_8).size
        if (nextBytes <= budgets[result.size + 1]) {
            result += json
            seen += key
            bytes = nextBytes
            if (result.size == limit || result.size == budgets.lastIndex) break
        }
    }
    return result
}

private fun JSONObject.tagged(tag: String, precedingWrappers: Int): JSONObject =
    put("tag", tag).apply {
        if (precedingWrappers > 0) put("detour", "ozero-chain-${precedingWrappers - 1}")
    }

// Cached subscription profiles are generated by ConfigBuilder. Never carry over arbitrary
// routing, listener, API, detour, or dialer options from an imported configuration.
internal fun cachedAutomaticOutbound(profile: DesktopSubscriptionProfile, ipv6Enabled: Boolean): JSONObject {
    require(!SingboxDesktopProfile.parse(profile.profileJson).manualOnly) {
        "Ручной профиль не поддерживает автоматический выбор и цепочки."
    }
    val root = JSONObject(profile.profileJson)
    require(root.optJSONObject("route")?.optString("final") == "proxy")
    val array = requireNotNull(root.optJSONArray("outbounds"))
    require(array.length() == 2)
    val outbounds = (0 until array.length()).map(array::getJSONObject)
    require(outbounds.count { it.optString("tag") == "direct" && it.optString("type") == "direct" } == 1)
    val proxy = outbounds.single { it.optString("tag") == "proxy" }
    val type = proxy.optString("type")
    val protocolFields = requireNotNull(AUTOMATIC_PROTOCOL_FIELDS[type])
    require(proxy.keys().asSequence().all { it in AUTOMATIC_COMMON_FIELDS || it in protocolFields })
    if (type != "hysteria2" || !proxy.has("server_ports")) {
        val port = requireNotNull(proxy.opt("server_port") as? Number).exactSingboxInt()
        require(port in 1..65535)
    }
    val server = proxy.optString("server")
    require(server.isNotBlank() && (ipv6Enabled || ':' !in server)) {
        "Узел цепочки sing-box требует IPv6."
    }
    if (type in setOf("hysteria2", "tuic", "anytls")) {
        val root = JSONObject().put("outbounds", JSONArray().put(proxy))
        val bean = requireNotNull(RawShareLinksParser.parse(root.toString()).singleOrNull())
        require(ConfigBuilder.supportedCanonicalBean(bean) != null)
    } else {
        validateAutomaticProtocol(proxy, type)
    }
    if (proxy.has("tls")) validateAutomaticTls(proxy.getJSONObject("tls"))
    if (proxy.has("transport")) validateAutomaticTransport(proxy.getJSONObject("transport"))
    return proxy
}

// A malformed cached candidate must not make the native runtime reject the entire URLTest
// set. Match the wire types and protocol choices admitted by the pinned sing-box runtime.
private fun validateAutomaticProtocol(proxy: JSONObject, type: String) {
    val credential = if (type == "vless" || type == "vmess") "uuid" else "password"
    require((proxy.opt(credential) as? String)?.isNotBlank() == true)
    when (type) {
        "vless" -> require(proxy.optionalString("flow") in setOf("", "xtls-rprx-vision"))
        "vmess" -> {
            require(ConfigBuilder.supportsNativeVmessCipher(proxy.optionalString("security")))
            if (proxy.has("alter_id")) {
                require(
                    requireNotNull(proxy.opt("alter_id") as? Number).exactSingboxInt() in 0..65535
                )
            }
        }
        "shadowsocks" -> validateAutomaticShadowsocks(proxy)
    }
    if (type == "vless" || type == "vmess") {
        require(proxy.optionalString("packet_encoding") in setOf("", "xudp", "packetaddr"))
    }
}

private fun JSONObject.optionalString(key: String): String =
    if (has(key)) requireNotNull(opt(key) as? String) else ""

private fun validateAutomaticShadowsocks(proxy: JSONObject) {
    val method = requireNotNull(proxy.opt("method") as? String)
    require(method in SHADOWSOCKS_METHODS)
    if (method.startsWith("2022-blake3-")) {
        val keys = proxy.getString("password").split(':')
        require(method != "2022-blake3-chacha20-poly1305" || keys.size == 1)
        val length = if (method == "2022-blake3-aes-128-gcm") 16 else 32
        for (key in keys) {
            // Go StdEncoding permits CR/LF, but requires a complete padded base64 quantum.
            val encoded = key.replace("\r", "").replace("\n", "")
            require(encoded.length % 4 == 0)
            val bytes = Base64.getDecoder().decode(encoded)
            try {
                require(bytes.size == length)
            } finally {
                bytes.fill(0)
            }
        }
    }
}

// Only carry the nested options emitted by ConfigBuilder. In particular, cached
// backups must not introduce disk-backed TLS material, external detours or hidden aliases.
private fun validateAutomaticTls(tls: JSONObject) {
    val fields = setOf("enabled", "server_name", "alpn", "reality", "utls", "insecure", "certificate", "disable_sni")
    require(tls.keys().asSequence().all { it in fields })
    for (key in tls.keys()) {
        val value = tls.get(key)
        when (key) {
            "enabled", "insecure", "disable_sni" -> require(value is Boolean)
            "alpn" -> require(value is JSONArray && (0 until value.length()).all { value.get(it) is String })
            "reality" -> validateAutomaticTlsOption(value, setOf("enabled", "public_key", "short_id"))
            "utls" -> validateAutomaticTlsOption(value, setOf("enabled", "fingerprint"))
            else -> require(value is String)
        }
    }
    if (tls.opt("enabled") == true) validateEnabledAutomaticTls(tls)
}

private fun validateEnabledAutomaticTls(tls: JSONObject) {
    val utls = tls.optJSONObject("utls")
    val utlsEnabled = utls?.opt("enabled") == true
    if (utlsEnabled) {
        val fingerprint = checkNotNull(utls).optionalString("fingerprint")
        // Reuse the shared Android/Desktop vocabulary, but do not normalize raw cached JSON.
        require(fingerprint.isEmpty() || normalizeSingboxUtlsFingerprint(fingerprint) == fingerprint)
    }
    val reality = tls.optJSONObject("reality")
    if (reality?.opt("enabled") == true) {
        require(utlsEnabled && tls.opt("disable_sni") != true)
        val key = reality.optionalString("public_key").replace("\r", "").replace("\n", "")
        // Native Reality uses RawURLEncoding, not the tolerant share-link canonicalizer.
        require('=' !in key && Base64.getUrlDecoder().decode(key).size == 32)
        val shortId = reality.optionalString("short_id")
        // The pinned native client decodes into an eight-byte buffer.
        require(
            shortId.length <= 16 &&
                shortId.length % 2 == 0 &&
                shortId.all {
                    it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
                }
        )
    }
    val certificate = tls.optionalString("certificate")
    if (certificate.isNotEmpty()) {
        val factory = CertificateFactory.getInstance("X.509")
        // The native cert pool also accepts at least one valid PEM block in a bundle.
        require(
            PEM_CERTIFICATE.findAll(certificate).any { block ->
                runCatching { factory.generateCertificate(block.value.byteInputStream()) }.isSuccess
            }
        )
    }
}

private fun validateAutomaticTlsOption(value: Any, fields: Set<String>) {
    require(value is JSONObject && value.keys().asSequence().all { it in fields })
    for (key in value.keys()) {
        require(if (key == "enabled") value.get(key) is Boolean else value.get(key) is String)
    }
}

private fun validateAutomaticTransport(transport: JSONObject) {
    val fields = when (transport.optString("type")) {
        "ws" -> setOf("type", "path", "headers", "max_early_data", "early_data_header_name")
        "grpc" -> setOf("type", "service_name")
        "http" -> setOf("type", "path", "host")
        "httpupgrade" -> setOf("type", "path", "host")
        else -> throw IllegalArgumentException("Unsupported cached sing-box transport")
    }
    require(transport.keys().asSequence().all { it in fields })
    for (key in transport.keys()) {
        validateAutomaticTransportField(transport, key)
    }
}

private fun validateAutomaticTransportField(transport: JSONObject, key: String) {
    val value = transport.get(key)
    when {
        key == "max_early_data" -> require(value is Number && value.exactSingboxInt() >= 0)
        // All three pinned HTTP transports call URLSetPath, which rejects a
        // malformed percent escape even in the raw query or fragment.
        key == "path" -> require(value is String && ConfigBuilder.supportsNativeHttpPath(value))
        key == "headers" -> require(
            value is JSONObject && value.keys().asSequence().all { it == "Host" && value.get(it) is String },
        )
        key == "host" && transport.optString("type") == "http" ->
            require(value is JSONArray && (0 until value.length()).all { value.get(it) is String })
        else -> require(value is String)
    }
}

private val AUTOMATIC_COMMON_FIELDS = setOf("type", "tag", "server", "server_port")
private val AUTOMATIC_PROTOCOL_FIELDS = mapOf(
    "vless" to setOf("uuid", "flow", "transport", "tls", "packet_encoding"),
    "vmess" to setOf("uuid", "alter_id", "security", "transport", "tls", "packet_encoding"),
    "trojan" to setOf("password", "transport", "tls"),
    "shadowsocks" to setOf("password", "method"),
    "hysteria2" to
        setOf("password", "server_ports", "hop_interval", "up_mbps", "down_mbps", "obfs", "network", "tls"),
    "tuic" to
        setOf(
            "password", "uuid", "congestion_control", "udp_relay_mode", "udp_over_stream", "zero_rtt_handshake",
            "heartbeat", "network", "tls",
        ),
    "anytls" to setOf("password", "idle_session_check_interval", "idle_session_timeout", "min_idle_session", "tls"),
)

private val SHADOWSOCKS_METHODS = setOf(
    "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305",
    "none", "aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305",
    "xchacha20-ietf-poly1305", "aes-128-ctr", "aes-192-ctr", "aes-256-ctr",
    "aes-128-cfb", "aes-192-cfb", "aes-256-cfb", "rc4-md5", "chacha20-ietf", "xchacha20",
)

private val PEM_CERTIFICATE = Regex("-----BEGIN CERTIFICATE-----[A-Za-z0-9+/= \r\n\t]+-----END CERTIFICATE-----")
