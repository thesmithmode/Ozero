package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject

/** Adjusts only the process configuration. The imported profile remains unchanged. */
internal fun SingboxDesktopProfile.runtimeJson(ipv6Enabled: Boolean): String {
    if (ipv6Enabled) return sourceJson
    require(upstreamHosts.none { ':' in it }) { IPV6_SERVER_ERROR }
    val root = JSONObject(sourceJson)
    val dns = root.optJSONObject("dns") ?: JSONObject().also { root.put("dns", it) }
    requireCanonicalSingboxFields(dns, "strategy", "rules", "servers")
    dns.put("strategy", "ipv4_only")
    val dnsRules = restrictDnsRules(dns.optJSONArray("rules"))
    var legacyFilters = false
    visitRules(dnsRules) { rule ->
        // Rule sets can contain legacy address filters, which cannot be inspected here.
        val hasAddressFilter = rule.has("ip_cidr") || rule.has("ip_is_private")
        val hasRuleSet = rule.has("rule_set") || rule.has("rule_set_ip_cidr_accept_empty")
        if (hasAddressFilter || hasRuleSet) {
            legacyFilters = true
        }
    }
    // sing-box 1.14 rejects query_type together with legacy address filters.
    dns.put(
        "rules",
        if (legacyFilters) {
            dnsRules
        } else {
            prependRule(
                dnsRules,
                JSONObject()
                    .put("query_type", JSONArray().put("AAAA"))
                    .put("action", "predefined")
                    .put("rcode", "NOERROR"),
            )
        },
    )
    val route = root.optJSONObject("route") ?: JSONObject().also { root.put("route", it) }
    requireCanonicalSingboxFields(route, "rules", "default_domain_resolver", "final")
    restrictResolver(route, "default_domain_resolver")
    val routeRules = route.optJSONArray("rules")
    visitRules(routeRules) { rule ->
        requireIpv4Host(rule.optString("override_address"))
        if (rule.optString("action") == "resolve") rule.put("strategy", "ipv4_only")
    }
    route.put(
        "rules",
        prependRule(routeRules, JSONObject().put("ip_cidr", JSONArray().put("::/0")).put("action", "reject")),
    )
    restrictEntries(root, dns)
    return root.toString()
}

private fun restrictEntries(root: JSONObject, dns: JSONObject) {
    val arrays = listOf(root.optJSONArray("outbounds"), root.optJSONArray("endpoints"), dns.optJSONArray("servers"))
    for (array in arrays) {
        if (array == null) continue
        for (index in 0 until array.length()) {
            val entry = array.optJSONObject(index) ?: continue
            restrictEntry(entry)
        }
    }
}

private fun restrictEntry(entry: JSONObject) {
    requireCanonicalSingboxFields(
        entry, "type", "server", "override_address", "address", "address_strategy", "strategy",
        "domain_resolver", "domain_strategy", "inet6_bind_address", "local_address", "peers", "allowed_ips",
    )
    requireIpv4Host(entry.optString("server"))
    requireIpv4Host(entry.optString("override_address"))
    if (entry.optString("type") == "wireguard") {
        restrictWireGuard(entry)
    } else if (!entry.has("type")) {
        // Legacy DNS addresses can be URLs. WireGuard addresses are local prefix lists.
        val host = entry.optString("address")
            .substringAfter("://").substringBefore('/').substringBefore('?')
        requireIpv4Host(host)
        if (entry.has("address")) {
            if (entry.has("address_strategy")) entry.put("address_strategy", "ipv4_only")
            if (entry.has("strategy")) entry.put("strategy", "ipv4_only")
        }
    }
    restrictResolver(entry, "domain_resolver")
    entry.remove("domain_strategy")
    entry.remove("inet6_bind_address")
}

private const val IPV6_SERVER_ERROR =
    "Профиль sing-box использует IPv6-адрес сервера. Выберите IPv4-узел или включите IPv6."

private fun requireIpv4Host(host: String) {
    require('[' !in host && ']' !in host && host.count { it == ':' } < 2) { IPV6_SERVER_ERROR }
}

private fun restrictWireGuard(entry: JSONObject) {
    restrictPrefixes(entry, "address")
    restrictPrefixes(entry, "local_address")
    val peers = entry.optJSONArray("peers") ?: return
    for (index in 0 until peers.length()) {
        val peer = peers.optJSONObject(index) ?: continue
        requireCanonicalSingboxFields(peer, "address", "server", "allowed_ips")
        requireIpv4Host(peer.optString("address"))
        requireIpv4Host(peer.optString("server"))
        restrictPrefixes(peer, "allowed_ips")
    }
}

/** Prefix fields accept either a string or an array in sing-box. */
private fun restrictPrefixes(owner: JSONObject, key: String) {
    val value = owner.opt(key)
    val prefixes = when (value) {
        is String -> JSONArray().put(value)
        is JSONArray -> value
        else -> return
    }
    val ipv4 = JSONArray()
    for (index in 0 until prefixes.length()) {
        val prefix = prefixes.optString(index)
        if (':' !in prefix) ipv4.put(prefix)
    }
    if (prefixes.length() == 0) return
    require(ipv4.length() > 0) { IPV6_SERVER_ERROR }
    owner.put(key, if (value is String) ipv4.getString(0) else ipv4)
}

private fun restrictDnsRules(rules: JSONArray?): JSONArray {
    val result = JSONArray()
    if (rules == null) return result
    for (index in 0 until rules.length()) {
        val rule = rules.optJSONObject(index) ?: continue
        requireCanonicalSingboxFields(
            rule, "strategy", "rules", "action", "timeout", "disable_cache", "disable_optimistic_cache",
            "rewrite_ttl", "client_subnet", "remove_client_subnet",
        )
        val hadStrategy = rule.has("strategy")
        rule.remove("strategy")
        val nested = rule.optJSONArray("rules")
        if (nested != null) rule.put("rules", restrictDnsRules(nested))
        // A route-options action containing only strategy has no effect after the global setting.
        val otherOptions = listOf(
            "timeout", "disable_cache", "disable_optimistic_cache",
            "rewrite_ttl", "client_subnet", "remove_client_subnet",
        )
        if (hadStrategy && rule.optString("action") == "route-options" && otherOptions.none { rule.has(it) }) continue
        result.put(rule)
    }
    return result
}

private fun prependRule(rules: JSONArray?, first: JSONObject): JSONArray = JSONArray().put(first).also { result ->
    if (rules != null) {
        for (index in 0 until rules.length()) result.put(rules.get(index))
    }
}

private fun restrictResolver(owner: JSONObject, key: String) {
    when (val resolver = owner.opt(key)) {
        is String -> owner.put(key, JSONObject().put("server", resolver).put("strategy", "ipv4_only"))
        is JSONObject -> {
            requireCanonicalSingboxFields(resolver, "strategy", "server")
            resolver.put("strategy", "ipv4_only")
        }
    }
}

private fun visitRules(rules: JSONArray?, visit: (JSONObject) -> Unit) {
    if (rules == null) return
    for (index in 0 until rules.length()) {
        val rule = rules.optJSONObject(index) ?: continue
        requireCanonicalSingboxFields(
            rule, "rules", "action", "strategy", "override_address", "ip_cidr", "ip_is_private",
            "rule_set", "rule_set_ip_cidr_accept_empty", "query_type", "rcode",
        )
        visit(rule)
        visitRules(rule.optJSONArray("rules"), visit)
    }
}
