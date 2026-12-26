package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.URI
import org.json.JSONException
import org.json.JSONObject

/** Public pack metadata. URLs are kept for the importer but never included in diagnostics. */
data class GfVpnCyberportalPack(val id: String, val label: String, val url: String) {
    override fun toString(): String = "GfVpnCyberportalPack(id=$id, <redacted>)"
}

/** Reads the public Cyberportal pack catalogue through the bounded HTTPS/DoH client. */
class GfVpnCyberportalCatalog(private val http: GfVpnHttpGet = GfVpnHttpClient()) {
    fun fetch(ipv6Enabled: Boolean = true): List<GfVpnCyberportalPack> {
        val body = http.get(URI(GfVpnPublicSource.CYBERPORTAL_CATALOG_URL), emptyMap(), ipv6Enabled)
        return parse(body)
    }

    internal fun parse(body: String): List<GfVpnCyberportalPack> = try {
        val json = JSONObject(body)
        val items = json.optJSONArray("items")
        if (json.opt("success") != true || items == null || items.length() !in 1..MAX_PACKS) {
            throw IOException("Каталог Cyberportal не содержит доступных подписок")
        }
        val seen = mutableSetOf<String>()
        buildList {
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index)
                    ?: throw IOException("Некорректный элемент каталога Cyberportal")
                val id = item.optString("id")
                val expectedUrl = "${GfVpnPublicSource.CYBERPORTAL_ORIGIN}/$id"
                val url = item.optString("url")
                if (!PACK_ID.matches(id) || !seen.add(id) || !isExpectedPackUrl(url, expectedUrl)) {
                    throw IOException("Некорректный элемент каталога Cyberportal")
                }
                val label = item.optString("label").ifBlank { item.optString("name") }
                    .filterNot { it.isISOControl() }.trim().take(MAX_LABEL_LENGTH)
                    .ifBlank { id }
                add(GfVpnCyberportalPack(id, label, url))
            }
        }
    } catch (failure: JSONException) {
        throw IOException("Не удалось прочитать каталог Cyberportal", failure)
    }

    private fun isExpectedPackUrl(url: String, expectedUrl: String): Boolean =
        url == expectedUrl && GfVpnPublicSource.isCyberportalPackUrl(url)

    companion object {
        private val PACK_ID = Regex("CP-[0-9]{3}")
        private const val MAX_PACKS = 64
        private const val MAX_LABEL_LENGTH = 80
    }
}
