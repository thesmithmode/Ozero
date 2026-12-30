package ru.ozero.desktop.engines.gfvpn

import ru.ozero.enginescore.settings.CyberportalCatalog

/**
 * Public v2ray-compatible list documented by its publisher:
 * https://github.com/Pawdroid/Free-servers#readme
 * Users must explicitly opt in; operators of listed nodes are independent third parties.
 */
internal object GfVpnPublicSource {
    const val URL = "https://raw.githubusercontent.com/Pawdroid/Free-servers/main/sub"
    const val CACHE_SOURCE = GfVpnV2Catalog.SUBSCRIPTION + URL
    const val CYBERPORTAL_ORIGIN = CyberportalCatalog.ORIGIN
    const val CYBERPORTAL_CATALOG_URL = CyberportalCatalog.CATALOG_URL
    private val CYBERPORTAL_PACK_PATH = Regex("/CP-[0-9]{3}")

    private fun matchesPublicUri(value: String, hostname: String, path: (String?) -> Boolean): Boolean = runCatching {
        val uri = java.net.URI(value)
        val secureOrigin = uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals(hostname, ignoreCase = true) &&
            uri.port in setOf(-1, 443)
        val hasNoExtras = uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null
        secureOrigin && hasNoExtras && path(uri.rawPath)
    }.getOrDefault(false)

    fun isCyberportalPackUrl(value: String): Boolean =
        matchesPublicUri(value, "warp-gen.cyb-portal.org") { it?.matches(CYBERPORTAL_PACK_PATH) == true }

    private fun isPawdroidUrl(value: String): Boolean =
        matchesPublicUri(value, "raw.githubusercontent.com") { it == "/Pawdroid/Free-servers/main/sub" }

    private fun isCyberportalCatalogUrl(value: String): Boolean =
        matchesPublicUri(value, "warp-gen.cyb-portal.org") { it == "/api/subscriptions" }

    fun isPublicSubscriptionUrl(value: String): Boolean = isPawdroidUrl(value) || isCyberportalPackUrl(value)

    fun isPublicHttpUrl(value: String): Boolean = isPublicSubscriptionUrl(value) || isCyberportalCatalogUrl(value)

    fun isPublicSubscriptionSource(source: String): Boolean =
        source.startsWith(GfVpnV2Catalog.SUBSCRIPTION) &&
            isPublicSubscriptionUrl(source.removePrefix(GfVpnV2Catalog.SUBSCRIPTION))
}

/** Do not allow a public feed to disable transport authentication or encryption. */
internal fun safePublicSourceNode(node: GfVpnNode): Boolean =
    !node.insecure && (node.protocol == GfVpnProtocol.WIREGUARD || node.security in setOf("tls", "reality"))

/** Reject non-routable and documentation ranges even if a platform reports them as global. */
internal fun isPublicSourceAddress(value: String): Boolean {
    if (!ru.ozero.desktop.vpn.core.DesktopInternetVerifier.isGlobalAddress(value)) return false
    val bytes = java.net.InetAddress.getByName(value).address.map { it.toInt() and 0xff }
    return if (bytes.size == 4) {
        bytes[0] < 224 && bytes.take(3) !in SPECIAL_IPV4_PREFIXES
    } else {
        val globalUnicast = (bytes[0] and 0xe0) == 0x20
        globalUnicast && bytes.take(4) != listOf(0x20, 0x01, 0x0d, 0xb8)
    }
}

private val SPECIAL_IPV4_PREFIXES = setOf(
    listOf(192, 0, 0),
    listOf(192, 0, 2),
    listOf(192, 88, 99),
    listOf(198, 51, 100),
    listOf(203, 0, 113),
)
