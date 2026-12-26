package ru.ozero.desktop

import java.net.URI
import org.json.JSONObject
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalCatalog
import ru.ozero.desktop.engines.gfvpn.GfVpnHttpClient
import ru.ozero.desktop.engines.gfvpn.GfVpnProtocol
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnSubscriptionSource

/** Explicit CI diagnostic: fetch only public metadata and CP-001; never dial listed nodes. */
internal object InstalledLinuxGfVpnPublicCatalogSmoke {
    fun run(): Boolean = try {
        val http = GfVpnHttpClient()
        val packs = GfVpnCyberportalCatalog(http).fetch(ipv6Enabled = false)
        val pack = packs.single { it.id == "CP-001" }
        val body = http.get(URI(pack.url), emptyMap(), false)
        val text = if (body.contains("://")) body else checkNotNull(GfVpnShareLinks.decodeBase64Text(body.trim()))
        val loaded = text.lineSequence().map(String::trim).count {
            it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//")
        }
        // Reuse the production admission/parser path, with the already fetched body.
        val nodes = GfVpnSubscriptionSource { _, _ -> body }.fetch(pack.url, ipv6Enabled = false)
        val counts = JSONObject()
        for (protocol in GfVpnProtocol.entries) counts.put(protocol.scheme, nodes.count { it.protocol == protocol })
        val vmessWsTls = nodes.count {
            it.protocol == GfVpnProtocol.VMESS && it.network == "ws" && it.security == "tls"
        }
        println(
            "OZERO_GFVPN_PUBLIC_CATALOG_COUNTS " + JSONObject()
                .put("loaded", loaded).put("accepted", nodes.size).put("vmessWsTls", vmessWsTls)
                .put("protocols", counts),
        )
        true
    } catch (_: Exception) {
        // The source and public network are external; do not emit links, keys, or exception details.
        println("OZERO_GFVPN_PUBLIC_CATALOG_UNAVAILABLE")
        false
    }
}
