package ru.ozero.desktop.engines.singbox

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

internal object DesktopSingboxChainConfig {
    fun build(selectedProfileJson: String, wrapperProfileJsons: List<String>): String {
        require(wrapperProfileJsons.size <= MAX_WRAPPERS) { "A desktop sing-box chain has too many wrapper profiles." }
        val selected = parseProfile(
            selectedProfileJson,
            requireChainOutbounds = wrapperProfileJsons.isNotEmpty(),
        )
        if (wrapperProfileJsons.isEmpty()) return selectedProfileJson
        val wrappers = wrapperProfileJsons.map { parseProfile(it, requireChainOutbounds = true) }
        val selectedOutbound = proxyOutbound(selected)
        val wrapperOutbounds = wrappers.map(::proxyOutbound)
        val outbounds = JSONArray()
        wrapperOutbounds.forEachIndexed { index, source ->
            val outbound = JSONObject(source.toString())
                .put("tag", "ozero-chain-$index")
            if (index > 0) {
                outbound.put("detour", "ozero-chain-${index - 1}")
            } else {
                outbound.remove("detour")
            }
            outbounds.put(outbound)
        }
        val finalOutbound = JSONObject(selectedOutbound.toString()).put("tag", "proxy")
        finalOutbound.put("detour", "ozero-chain-${wrapperOutbounds.lastIndex}")
        outbounds.put(finalOutbound)
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        selected.put("outbounds", outbounds)
        selected.optJSONObject("dns")?.optJSONArray("servers")?.let { servers ->
            for (index in 0 until servers.length()) {
                servers.optJSONObject(index)?.takeIf { it.optString("type") != "local" }
                    ?.put("detour", "proxy")
            }
        }
        return selected.toString()
    }

    private fun parseProfile(value: String, requireChainOutbounds: Boolean): JSONObject {
        val root = try {
            JSONObject(value)
        } catch (_: RuntimeException) {
            throw IOException("A sing-box chain profile is not valid JSON.")
        }
        val route = root.optJSONObject("route")
            ?: throw IOException("A sing-box chain profile has no route configuration.")
        if (route.optString("final") != "proxy") {
            throw IOException("A sing-box chain profile must route through its proxy outbound.")
        }
        if (containsBypassOutbound(route)) {
            throw IOException("A sing-box chain profile contains a route that bypasses its proxy outbound.")
        }
        val outbounds = root.optJSONArray("outbounds")
            ?: throw IOException("A sing-box chain profile has no outbounds.")
        val tags = (0 until outbounds.length()).map { index ->
            outbounds.optJSONObject(index)?.optString("tag")
                ?: throw IOException("A sing-box chain profile has an invalid outbound.")
        }
        if (
            tags.count { it == "proxy" } != 1 ||
            (
                requireChainOutbounds &&
                    (tags.count { it == "direct" } != 1 || tags.any { it !in setOf("proxy", "direct") })
                )
        ) {
            throw IOException("A sing-box chain profile must contain only proxy and direct outbounds.")
        }
        return root
    }

    private fun containsBypassOutbound(value: Any?): Boolean = when (value) {
        is JSONObject -> value.keys().asSequence().any { key ->
            (key == "outbound" && value.optString(key) != "proxy") || containsBypassOutbound(value.opt(key))
        }
        is JSONArray -> (0 until value.length()).any { containsBypassOutbound(value.opt(it)) }
        else -> false
    }

    private fun proxyOutbound(root: JSONObject): JSONObject {
        val outbounds = root.getJSONArray("outbounds")
        return (0 until outbounds.length()).map(outbounds::getJSONObject).single { it.optString("tag") == "proxy" }
    }

    private const val MAX_WRAPPERS = 8
}
