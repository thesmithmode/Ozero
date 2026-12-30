package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject

internal fun compiledOutboundTags(rules: JSONArray): Set<String> = buildSet {
    for (index in 0 until rules.length()) {
        val tag = rules.getJSONObject(index).optString("outbound")
        if (tag.isNotBlank()) add(tag)
    }
}

internal fun buildPolicyRoute(
    realDnsTag: String,
    finalTag: String,
    rules: JSONArray,
    ruleSets: JSONArray? = null,
): JSONObject {
    // Dial-side lookups must use the protected default. Explicit Direct DNS is
    // selected only by DNS rules, where the question and rule order are known.
    val route = JSONObject()
        .put("find_process", true)
        .put("auto_detect_interface", true)
        .put("default_domain_resolver", realDnsTag)
        .put("final", finalTag)
        .put("rules", rules)
    if (ruleSets != null && ruleSets.length() > 0) route.put("rule_set", ruleSets)
    return route
}

internal fun legacyPolicyRules(routeRules: JSONArray, usedBridge: Boolean): JSONArray =
    withPolicyDnsHijack(routeRules, sniff = !usedBridge)

internal fun buildPolicyRouteRules(routeRules: JSONArray, usedBridge: Boolean): JSONArray {
    // Protocol matchers need sniffed metadata even when a bridge carries the traffic.
    val needsSniff = (0 until routeRules.length()).any { hasProtocolMatcher(routeRules.getJSONObject(it)) }
    val rules = withPolicyDnsHijack(routeRules, sniff = !usedBridge || needsSniff)
    requirePolicyRuleLimit(rules)
    return rules
}

private fun withPolicyDnsHijack(routeRules: JSONArray, sniff: Boolean): JSONArray {
    val rules = JSONArray()
    if (sniff) rules.put(JSONObject().put("action", "sniff"))
    rules.put(JSONObject().put("protocol", JSONArray().put("dns")).put("action", "hijack-dns"))
    rules.put(JSONObject().put("port", JSONArray().put(53)).put("action", "hijack-dns"))
    for (index in 0 until routeRules.length()) rules.put(routeRules.getJSONObject(index))
    return rules
}

private fun hasProtocolMatcher(rule: JSONObject): Boolean {
    if (rule.has("protocol")) return true
    val children = rule.optJSONArray("rules") ?: return false
    return (0 until children.length()).any { index ->
        children.optJSONObject(index)?.let(::hasProtocolMatcher) == true
    }
}
