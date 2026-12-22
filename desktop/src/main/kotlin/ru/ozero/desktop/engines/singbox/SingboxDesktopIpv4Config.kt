package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject

/** Adjusts only the process configuration. The imported profile remains unchanged. */
internal fun SingboxDesktopProfile.runtimeJson(ipv6Enabled: Boolean): String {
    if (ipv6Enabled) return sourceJson
    require(upstreamHosts.none { ':' in it }) {
        "Профиль sing-box использует IPv6-адрес сервера. Выберите IPv4-узел или включите IPv6."
    }
    val root = JSONObject(sourceJson)
    val dns = root.optJSONObject("dns") ?: JSONObject().also { root.put("dns", it) }
    dns.put("strategy", "ipv4_only")
    val dnsRules = dns.optJSONArray("rules")
    visitRules(dnsRules) { rule ->
        if (rule.has("strategy")) rule.put("strategy", "ipv4_only")
    }
    dns.put(
        "rules",
        prependRule(
            dnsRules,
            JSONObject().put("query_type", JSONArray().put("AAAA")).put("action", "predefined").put("rcode", "NOERROR"),
        ),
    )
    val route = root.optJSONObject("route") ?: JSONObject().also { root.put("route", it) }
    restrictResolver(route, "default_domain_resolver")
    val routeRules = route.optJSONArray("rules")
    visitRules(routeRules) { rule ->
        if (rule.optString("action") == "resolve") rule.put("strategy", "ipv4_only")
    }
    route.put("rules", prependRule(routeRules, JSONObject().put("ip_cidr", JSONArray().put("::/0")).put("action", "reject")))
    for (array in listOf(root.optJSONArray("outbounds"), root.optJSONArray("endpoints"), dns.optJSONArray("servers"))) {
        if (array == null) continue
        for (index in 0 until array.length()) {
            val entry = array.optJSONObject(index) ?: continue
            val server = entry.optString("server")
            val legacyAddress = entry.optString("address").substringAfter("://").substringBefore('/').substringBefore('?')
            require(
                !server.contains('[') && server.count { it == ':' } < 2 &&
                    !legacyAddress.contains('[') && legacyAddress.count { it == ':' } < 2,
            ) {
                "Профиль sing-box использует IPv6-адрес сервера. Выберите IPv4-узел или включите IPv6."
            }
            restrictResolver(entry, "domain_resolver")
            entry.remove("domain_strategy")
            entry.remove("inet6_bind_address")
        }
    }
    return root.toString()
}

private fun prependRule(rules: JSONArray?, first: JSONObject): JSONArray = JSONArray().put(first).also { result ->
    if (rules != null) {
        for (index in 0 until rules.length()) result.put(rules.get(index))
    }
}

private fun restrictResolver(owner: JSONObject, key: String) {
    when (val resolver = owner.opt(key)) {
        is String -> owner.put(key, JSONObject().put("server", resolver).put("strategy", "ipv4_only"))
        is JSONObject -> resolver.put("strategy", "ipv4_only")
    }
}

private fun visitRules(rules: JSONArray?, visit: (JSONObject) -> Unit) {
    if (rules == null) return
    for (index in 0 until rules.length()) {
        val rule = rules.optJSONObject(index) ?: continue
        visit(rule)
        visitRules(rule.optJSONArray("rules"), visit)
    }
}
