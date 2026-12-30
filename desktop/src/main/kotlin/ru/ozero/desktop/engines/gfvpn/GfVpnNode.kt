package ru.ozero.desktop.engines.gfvpn

import java.security.MessageDigest
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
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
    val xhttpSettings: ru.ozero.enginescore.XhttpSettings? = null,
    internal val unsupportedXhttp: Boolean = false,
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
        if (network == "xhttp" && xhttpSettings != null) {
            val settings = xhttpSettings
            val fields = listOf(
                secret, flow, encryption, alterId.toString(), network, security, sni, fingerprint,
                publicKey, shortId, spiderX, path, hostHeader, serviceName, headerType,
                insecure.toString(), pinSha256, verifyName, grpcAuthority,
                settings.mode, settings.noGRPCHeader.toString(), settings.noSSEHeader.toString(),
                settings.xPaddingObfsMode.toString(),
            )
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { output ->
                (fields + alpn.size.toString() + alpn).forEach { field ->
                    val encoded = field.toByteArray(Charsets.UTF_8)
                    output.writeInt(encoded.size)
                    output.write(encoded)
                }
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
            protocol.scheme + "://" + host.lowercase(Locale.ROOT) + ":" + portSpec +
                ":xh:" + HexFormat.of().formatHex(digest)
        } else if (protocol == GfVpnProtocol.WIREGUARD) {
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
    fun fromName(name: String): String? = ru.ozero.singboxfmt.singboxCountryFromName(name, allowAmbiguousTokens = true)

    fun normalize(code: String): String? = ru.ozero.singboxfmt.normalizeSingboxCountry(code)
}
