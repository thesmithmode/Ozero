package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject

internal fun buildPolicyRouteRules(routeRules: JSONArray, usedBridge: Boolean): JSONArray {
    val rules = JSONArray()
    // Protocol matchers need sniffed metadata even when a bridge carries the traffic.
    val needsSniff = (0 until routeRules.length()).any { hasProtocolMatcher(routeRules.getJSONObject(it)) }
    if (!usedBridge || needsSniff) rules.put(JSONObject().put("action", "sniff"))
    rules.put(JSONObject().put("protocol", JSONArray().put("dns")).put("action", "hijack-dns"))
    rules.put(JSONObject().put("port", JSONArray().put(53)).put("action", "hijack-dns"))
    for (index in 0 until routeRules.length()) rules.put(routeRules.getJSONObject(index))
    require(rules.length() <= MAX_LINUX_POLICY_RULES) {
        "Routing groups expand beyond the Linux policy router rule limit"
    }
    return rules
}

private fun hasProtocolMatcher(rule: JSONObject): Boolean {
    if (rule.has("protocol")) return true
    val children = rule.optJSONArray("rules") ?: return false
    return (0 until children.length()).any { index ->
        children.optJSONObject(index)?.let(::hasProtocolMatcher) == true
    }
}

private fun policyRuleNeedsIpResolution(rule: JSONObject): Boolean {
    if (rule.has("ip_cidr") || rule.has("ip_is_private")) return true
    val tags = when (val value = rule.opt("rule_set")) {
        is String -> listOf(value)
        is JSONArray -> (0 until value.length()).map { value.opt(it) as? String }
        else -> if (rule.has("rule_set")) return true else emptyList()
    }
    if (tags.any { it == null || (!it.startsWith("rs-geosite-") && !it.startsWith("rs-karing-geosite-")) }) {
        return true
    }
    val children = rule.optJSONArray("rules") ?: return false
    return (0 until children.length()).any { index ->
        children.optJSONObject(index)?.let(::policyRuleNeedsIpResolution) == true
    }
}

private const val MAX_LINUX_POLICY_RULES = 1_024

internal fun validatePolicyResolveRules(rules: JSONArray, realDnsTag: String, byeDpiTag: String?) {
    require(rules.length() <= MAX_LINUX_POLICY_RULES) {
        "Routing groups expand beyond the Linux policy router rule limit"
    }
    var globallyResolved = false
    var seenRoute = false
    val first = rules.optJSONObject(0)
    val routingStart = if (first?.optString("action") == "sniff" && first.length() == 1) 3 else 2
    for (index in 0 until rules.length()) {
        val rule = rules.optJSONObject(index)
            ?: throw IllegalArgumentException("sing-box route rules must be objects.")
        if (index < routingStart) continue // The exact DNS interception prefix is checked separately.
        when (rule.optString("action")) {
            "resolve" -> {
                val global =
                    !globallyResolved && !seenRoute && rule.keys().asSequence().toSet() == setOf("action", "server")
                val scoped =
                    !globallyResolved &&
                        isMatchingByeDpiResolve(rule, rules.optJSONObject(index + 1), realDnsTag, byeDpiTag)
                require(rule.optString("server") == realDnsTag && (global || scoped)) {
                    "Policy route resolution must use the protected DNS resolver before routing."
                }
                if (global) globallyResolved = true
            }
            "route" -> {
                validatePolicyRouteResolution(
                    rule, rules.optJSONObject(index - 1), globallyResolved, realDnsTag, byeDpiTag,
                )
                seenRoute = true
            }
            else -> throw IllegalArgumentException("Policy route action is invalid.")
        }
    }
}

private fun validatePolicyRouteResolution(
    rule: JSONObject,
    precedingRule: JSONObject?,
    globallyResolved: Boolean,
    realDnsTag: String,
    byeDpiTag: String?,
) {
    require(globallyResolved || !policyRuleNeedsIpResolution(rule)) {
        "IP policy routes require protected DNS resolution."
    }
    if (byeDpiTag != null && rule.optString("outbound") == byeDpiTag && !globallyResolved) {
        require(isMatchingByeDpiResolve(precedingRule, rule, realDnsTag, byeDpiTag)) {
            "Marked ByeDPI requires numeric destination resolution before its route."
        }
    }
}

private fun isMatchingByeDpiResolve(
    resolve: JSONObject?, route: JSONObject?, dnsTag: String, byeDpiTag: String?,
): Boolean = byeDpiTag != null &&
    resolve != null &&
    route != null &&
    route.optString("action") == "route" &&
    route.optString("outbound") == byeDpiTag &&
    resolve.similar(numericDestinationResolveRule(route, dnsTag))

internal fun requirePolicyDnsHijack(rules: JSONArray?) {
    require(rules != null) { "Policy DNS interception rules are required." }
    val first = rules.optJSONObject(0)
    val offset = if (first?.optString("action") == "sniff" && first.length() == 1) 1 else 0
    val protocol = rules.optJSONObject(offset)
    val port = rules.optJSONObject(offset + 1)
    val protocols = protocol?.optJSONArray("protocol")
    val ports = port?.optJSONArray("port")
    require(
        protocol?.length() == 2 &&
            protocol.optString("action") == "hijack-dns" &&
            protocols?.length() == 1 &&
            protocols.optString(0) == "dns" &&
            port?.length() == 2 &&
            port.optString("action") == "hijack-dns" &&
            ports?.length() == 1 &&
            (ports.opt(0) as? Number)?.toString()?.toBigDecimalOrNull()?.compareTo(java.math.BigDecimal.valueOf(53)) ==
            0,
    ) { "Policy DNS interception must precede all routing rules." }
}
