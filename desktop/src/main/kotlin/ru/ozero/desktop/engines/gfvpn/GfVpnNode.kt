package ru.ozero.desktop.engines.gfvpn

import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale

/** Child-process runtimes gfVPN v2 drives. */
enum class GfVpnRuntimeKind { XRAY, HYSTERIA, SINGBOX }

/**
 * Proxy protocols gfVPN v2 can run: Xray-core outbounds, the standalone hysteria2 client and
 * WARP/WireGuard keys through the bundled sing-box WireGuard endpoint.
 */
enum class GfVpnProtocol(
    val scheme: String,
    val runtime: GfVpnRuntimeKind,
) {
    VLESS("vless", GfVpnRuntimeKind.XRAY),
    VMESS("vmess", GfVpnRuntimeKind.XRAY),
    TROJAN("trojan", GfVpnRuntimeKind.XRAY),
    HYSTERIA2("hy2", GfVpnRuntimeKind.HYSTERIA),
    WIREGUARD("wireguard", GfVpnRuntimeKind.SINGBOX),
}

/**
 * One gfVPN v2 server parsed from a standard share link. [secret] is the VLESS/VMess UUID,
 * the Trojan password, the hysteria2 auth string or the WireGuard private key; [portSpec] keeps
 * hysteria2 port hopping ranges. For WireGuard [publicKey] is the peer key.
 */
data class GfVpnNode(
    val protocol: GfVpnProtocol,
    val name: String,
    val host: String,
    val port: Int,
    val secret: String,
    val portSpec: String = port.toString(),
    val flow: String = "",
    val encryption: String = "",
    val alterId: Int = 0,
    val network: String = "tcp",
    val security: String = "none",
    val sni: String = "",
    val fingerprint: String = "",
    val alpn: List<String> = emptyList(),
    val publicKey: String = "",
    val shortId: String = "",
    val spiderX: String = "",
    val path: String = "",
    val hostHeader: String = "",
    val serviceName: String = "",
    val headerType: String = "",
    val mode: String = "",
    val insecure: Boolean = false,
    val pinSha256: String = "",
    val verifyName: String = "",
    val obfs: String = "",
    val obfsPassword: String = "",
    val localAddresses: List<String> = emptyList(),
    val reserved: List<Int> = emptyList(),
    val mtu: Int = 0,
    val countryCode: String? = null,
    /** Original share link, kept so caches and settings can store nodes as standard links. */
    val link: String = "",
    /** gRPC :authority may differ from both the address and the TLS server name. */
    val grpcAuthority: String = "",
) {
    init {
        require(host.isNotBlank()) { "gfVPN node host is required" }
        require(port in 1..MAX_PORT) { "gfVPN node port is invalid" }
        require(secret.isNotEmpty()) { "gfVPN node credentials are required" }
    }

    /** Country code used by country selection: explicit backend value first, then the node name. */
    val country: String? get() = countryCode ?: GfVpnCountries.fromName(name)

    /** The pre-WireGuard-identity selection key; retained for already saved selections. */
    internal val legacyKey: String =
        protocol.scheme + "://" + host.lowercase(Locale.ROOT) + ":" + portSpec + "#" + name

    /** Stable server identity. WireGuard variants sharing an endpoint and name must remain selectable. */
    val key: String =
        if (protocol == GfVpnProtocol.WIREGUARD) {
            val publicIdentity = publicKey + "\n" + localAddresses.sorted().joinToString("\n")
            val fingerprint = MessageDigest.getInstance("SHA-256").digest(publicIdentity.toByteArray(Charsets.UTF_8))
            legacyKey + ":wg:" + HexFormat.of().formatHex(fingerprint)
        } else {
            legacyKey
        }

    internal fun supportsAddressFamily(ipv6Enabled: Boolean): Boolean {
        if (ipv6Enabled) return true
        if (':' in host) return false
        return protocol != GfVpnProtocol.WIREGUARD || localAddresses.any { ':' !in it }
    }

    /** Short label for UI lists. */
    val label: String get() = name.ifBlank { host + ":" + portSpec }

    override fun toString(): String = "GfVpnNode(protocol=$protocol, <redacted>)"

    companion object {
        const val MAX_PORT = 65_535
    }
}

/** Resolves ISO country codes from typical node names ("🇩🇪 Frankfurt", "[NL] Amsterdam", "DE-1"). */
object GfVpnCountries {
    private const val REGIONAL_INDICATOR_A = 0x1F1E6
    private const val REGIONAL_INDICATOR_Z = 0x1F1FF
    private val TOKEN = Regex("(?<![A-Za-z])([A-Z]{2})(?![A-Za-z])")
    private val KNOWN: Set<String> = Locale.getISOCountries().toSet() + setOf("UK")

    fun fromName(name: String): String? {
        val codePoints = name.codePoints().toArray()
        for (index in 0 until codePoints.size - 1) {
            val first = codePoints[index]
            val second = codePoints[index + 1]
            if (first in REGIONAL_INDICATOR_A..REGIONAL_INDICATOR_Z &&
                second in REGIONAL_INDICATOR_A..REGIONAL_INDICATOR_Z
            ) {
                return normalize(
                    String(charArrayOf('A' + (first - REGIONAL_INDICATOR_A), 'A' + (second - REGIONAL_INDICATOR_A))),
                )
            }
        }
        return TOKEN
            .findAll(name)
            .map { it.groupValues[1] }
            .firstOrNull { it in KNOWN }
            ?.let(::normalize)
    }

    fun normalize(code: String): String? {
        val upper = code.trim().uppercase(Locale.ROOT)
        val mapped = if (upper == "UK") "GB" else upper
        return mapped.takeIf { it.length == 2 && it in KNOWN }
    }
}
