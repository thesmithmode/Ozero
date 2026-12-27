package ru.ozero.enginescore

import org.json.JSONObject

/** Match native outbound identities to the exact running config. No endpoints or tags enter route events. */
class SingboxRoutes(config: String) {
    class Hop internal constructor(val outbound: RouteOutbound, val upstream: Hop?) {
        internal val depth: Int = 1 + (upstream?.depth ?: 0)
        val path = when {
            upstream != null -> RoutePath.CHAIN
            outbound == RouteOutbound.DIRECT -> RoutePath.DIRECT
            else -> RoutePath.PROXY
        }
    }

    private val byTag = runCatching { buildRoutes(JSONObject(config)) }.getOrDefault(emptyMap())
    val canObserve: Boolean get() = byTag.isNotEmpty()

    fun resolve(tag: String, type: String): Hop? =
        byTag[tag]?.takeIf { it.outbound.name.equals(type, ignoreCase = true) }

    private fun buildRoutes(config: JSONObject): Map<String, Hop> {
        if (config.hasAlias("outbounds", "endpoints")) return emptyMap()
        val entries = mutableMapOf<String, JSONObject>()
        for (key in listOf("outbounds", "endpoints")) {
            val array = config.optJSONArray(key) ?: continue
            for (index in 0 until array.length()) {
                val entry = array.getJSONObject(index)
                if (entry.hasAlias("type", "tag", "detour")) return emptyMap()
                val tag = entry.optString("tag").ifEmpty { index.toString() }
                if (tag.any { it.isISOControl() }) return emptyMap()
                if (entries.put(tag, entry) != null) return emptyMap()
            }
        }
        val resolved = mutableMapOf<String, Hop>()
        fun build(tag: String, remaining: Int): Hop? {
            if (remaining == 0) return null
            resolved[tag]?.let { hop -> return hop.takeIf { it.depth <= remaining } }
            val entry = entries[tag] ?: return null
            val type = singboxOutbound(entry.optString("type")) ?: return null
            val detour = entry.optString("detour")
            val upstream = if (detour.isEmpty()) null else (build(detour, remaining - 1) ?: return null)
            return Hop(type, upstream).also { resolved[tag] = it }
        }
        entries.keys.forEach { build(it, MAX_ROUTE_HOPS) }
        return resolved
    }

    private fun JSONObject.hasAlias(vararg fields: String): Boolean =
        keys().asSequence().any { key -> key !in fields && key.lowercase() in fields }
}

internal const val MAX_ROUTE_HOPS = 16

fun singboxOutbound(type: String): RouteOutbound? =
    RouteOutbound.entries.firstOrNull { it != RouteOutbound.WARP && it.name.equals(type, ignoreCase = true) }
