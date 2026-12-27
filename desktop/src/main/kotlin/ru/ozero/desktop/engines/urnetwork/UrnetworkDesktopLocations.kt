package ru.ozero.desktop.engines.urnetwork

import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/** Only public geographic location identities returned by the pinned SDK, never a peer/client identity. */
data class UrnetworkDesktopLocationChoice(
    val id: String,
    val name: String,
    val type: String,
    val countryCode: String?,
) {
    init {
        require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false))
        require(name.isNotBlank() && name.length <= MAX_NAME && name.none(Char::isISOControl))
        require(type in LOCATION_TYPES)
        require(countryCode == null || countryCode.matches(Regex("[A-Z]{2}")))
    }

    internal fun nativeJson(): String = JSONObject()
        .put("connect_location_id", JSONObject().put("location_id", id))
        .put("name", name)
        .put("location_type", type)
        .apply { countryCode?.let { put("country_code", it) } }
        .toString()

    internal fun encode(): String = nativeJson()

    companion object {
        private const val MAX_NAME = 160
        private const val MAX_SELECTION = 1024
        private val LOCATION_TYPES = setOf("country", "region", "city")
        private val PERSISTED_KEYS = setOf("connect_location_id", "name", "location_type", "country_code")

        internal fun decode(encoded: String): UrnetworkDesktopLocationChoice {
            require(encoded.length <= MAX_SELECTION)
            val item = JSONObject(encoded)
            require(item.keys().asSequence().all(PERSISTED_KEYS::contains))
            return requireNotNull(fromSdk(item))
        }

        internal fun fromSdk(item: JSONObject): UrnetworkDesktopLocationChoice? = runCatching {
            val identity = item.getJSONObject("connect_location_id")
            require(identity.keys().asSequence().all { it == "location_id" })
            require(!item.optBoolean("network_peer"))
            val country = (item.opt("country_code") as? String)
                ?.takeIf(String::isNotBlank)?.uppercase(Locale.ROOT)
            UrnetworkDesktopLocationChoice(
                identity.getString("location_id"),
                item.getString("name"),
                item.getString("location_type"),
                country,
            )
        }.getOrNull()
    }
}

internal data class UrnetworkDesktopLocationItem(
    val location: UrnetworkDesktopLocationChoice,
    val providers: Int?,
    val bestMatch: Boolean = false,
    val isStable: Boolean = true,
    val isStrongPrivacy: Boolean = false,
)

internal fun parseUrnetworkDesktopLocations(raw: String): List<UrnetworkDesktopLocationItem> {
    require(raw.length <= 2 * 1024 * 1024) { "URnetwork location list exceeds its size limit" }
    val root = JSONObject(raw)
    val locations = linkedMapOf<String, UrnetworkDesktopLocationItem>()
    val groups = listOf("BestMatches", "Promoted", "Countries", "Regions", "Cities")
    require(groups.any(root::has)) { "URnetwork location list has an unknown format" }
    for (group in groups) {
        if (!root.has(group) || root.isNull(group)) continue
        val array = root.getJSONArray(group)
        require(array.length() <= 4096) { "URnetwork location group exceeds its size limit" }
        for (index in 0 until array.length()) {
            val entry = array.optJSONObject(index) ?: continue
            val item = parseUrnetworkLocationItem(entry, group == "BestMatches") ?: continue
            locations.putIfAbsent(item.location.id, item)
            if (locations.size == 2048) return locations.values.toList()
        }
    }
    return locations.values.toList()
}

private fun parseUrnetworkLocationItem(entry: JSONObject, bestMatch: Boolean): UrnetworkDesktopLocationItem? {
    val location = UrnetworkDesktopLocationChoice.fromSdk(entry) ?: return null
    val raw = entry.opt("provider_count")
    val providers = if (raw is Int || raw is Long) {
        (raw as Number).toLong().takeIf { it in 0..Int.MAX_VALUE }?.toInt()
    } else {
        null
    }
    return UrnetworkDesktopLocationItem(
        location, providers, bestMatch,
        isStable = entry.opt("stable") as? Boolean ?: true,
        isStrongPrivacy = entry.opt("strong_privacy") as? Boolean ?: false,
    )
}
