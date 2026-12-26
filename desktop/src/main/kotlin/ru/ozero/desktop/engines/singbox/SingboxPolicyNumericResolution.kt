package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject

/** CIADPI intentionally has -N. Resolve only where a numeric-only egress actually matches. */
internal fun withNumericByeDpiResolution(rules: JSONArray, byeDpiTag: String?, dnsTag: String): JSONArray {
    // Preserve an existing global IP/Bridge resolution rule; it already establishes numeric addresses.
    if (byeDpiTag == null ||
        (0 until rules.length()).any { rules.getJSONObject(it).optString("action") == "resolve" }
    ) {
        return rules
    }
    return JSONArray().apply {
        for (index in 0 until rules.length()) {
            val route = rules.getJSONObject(index)
            if (route.optString("action") == "route" && route.optString("outbound") == byeDpiTag) {
                // Copy exactly the selected group's predicate, including nested logical selectors.
                // Earlier BLOCK/other-engine rules still terminate matching before this DNS action.
                put(numericDestinationResolveRule(route, dnsTag))
            }
            put(route)
        }
    }
}

internal fun numericDestinationResolveRule(route: JSONObject, dnsTag: String): JSONObject =
    JSONObject(route.toString()).apply {
        remove("outbound")
        remove("preferred_by")
        put("action", "resolve")
        put("server", dnsTag)
    }
