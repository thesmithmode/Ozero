package ru.ozero.enginescore.settings

import java.io.IOException
import java.net.URI
import org.json.JSONException
import org.json.JSONObject

data class CyberportalPack(val id: String, val label: String, val url: String) {
    override fun toString(): String = "CyberportalPack(id=$id, <redacted>)"
}

class CyberportalCatalog(private val get: (URI, Boolean) -> String) {
    fun fetch(ipv6Enabled: Boolean = true): List<CyberportalPack> =
        parse(get(URI(CATALOG_URL), ipv6Enabled))

    fun parse(body: String): List<CyberportalPack> = try {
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
                val url = item.optString("url")
                if (!PACK_ID.matches(id) || !seen.add(id) || url != "$ORIGIN/$id") {
                    throw IOException("Некорректный элемент каталога Cyberportal")
                }
                val label = item.optString("label").ifBlank { item.optString("name") }
                    .filterNot { it.isISOControl() }.trim().take(MAX_LABEL_LENGTH)
                    .ifBlank { id }
                add(CyberportalPack(id, label, url))
            }
        }
    } catch (failure: JSONException) {
        throw IOException("Не удалось прочитать каталог Cyberportal", failure)
    }

    companion object {
        const val ORIGIN = "https://warp-gen.cyb-portal.org"
        const val CATALOG_URL = "$ORIGIN/api/subscriptions"
        private val PACK_ID = Regex("CP-[0-9]{3}")

        fun packId(value: String): String? {
            val id = value.substringAfterLast('/')
            return id.takeIf { PACK_ID.matches(id) && matchesPublicUri(value, URI(ORIGIN).host) { it == "/$id" } }
        }

        fun matchesPublicUri(value: String, hostname: String, path: (String?) -> Boolean): Boolean = runCatching {
            val uri = URI(value)
            val secureOrigin = uri.scheme.equals("https", ignoreCase = true) &&
                uri.host.equals(hostname, ignoreCase = true) &&
                uri.port in setOf(-1, 443)
            val hasNoExtras = uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null
            secureOrigin && hasNoExtras && path(uri.rawPath)
        }.getOrDefault(false)

        private const val MAX_PACKS = 64
        private const val MAX_LABEL_LENGTH = 80
    }
}
