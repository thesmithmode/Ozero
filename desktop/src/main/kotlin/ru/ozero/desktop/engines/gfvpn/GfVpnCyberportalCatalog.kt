package ru.ozero.desktop.engines.gfvpn

import ru.ozero.enginescore.settings.CyberportalCatalog
data class GfVpnCyberportalPack(val id: String, val label: String, val url: String) {
    override fun toString(): String = "GfVpnCyberportalPack(id=$id, <redacted>)"
}

class GfVpnCyberportalCatalog(http: GfVpnHttpGet = GfVpnHttpClient()) {
    private val catalog = CyberportalCatalog { uri, ipv6Enabled -> http.get(uri, emptyMap(), ipv6Enabled) }

    fun fetch(ipv6Enabled: Boolean = true): List<GfVpnCyberportalPack> =
        catalog.fetch(ipv6Enabled).map { GfVpnCyberportalPack(it.id, it.label, it.url) }

    internal fun parse(body: String): List<GfVpnCyberportalPack> =
        catalog.parse(body).map { GfVpnCyberportalPack(it.id, it.label, it.url) }
}
