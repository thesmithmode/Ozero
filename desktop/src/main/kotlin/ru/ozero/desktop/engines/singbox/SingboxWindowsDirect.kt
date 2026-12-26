package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject

private const val MAX_WINDOWS_POLICY_RULES = 1_024

internal fun applyWindowsDirectEndpoint(root: JSONObject, endpoint: WindowsDirectSocksEndpoint) {
    val outbounds = root.getJSONArray("outbounds")
    val matches = (0 until outbounds.length()).filter { outbounds.getJSONObject(it).opt("tag") == "direct" }
    require(matches.size == 1) { "The direct policy outbound is invalid." }
    val index = matches.single()
    val original = outbounds.getJSONObject(index)
    require(original.keySet() == setOf("type", "tag") && original.opt("type") == "direct") {
        "The direct policy outbound is invalid."
    }
    outbounds.put(
        index,
        JSONObject().put("type", "socks").put("tag", "direct").put("server", "127.0.0.1")
            .put("server_port", endpoint.port).put("version", "5")
            .put("username", endpoint.credentials.username).put("password", endpoint.credentials.password),
    )
    addWindowsDirectResolution(root.getJSONObject("route"))
    val servers = root.getJSONObject("dns").getJSONArray("servers")
    for (position in 0 until servers.length()) {
        val server = servers.getJSONObject(position)
        if (server.opt("tag") == SingboxPolicyTunConfig.DIRECT_DNS_TAG) {
            require(!server.has("detour") && !server.has("bind_interface")) { "The direct DNS resolver is invalid." }
            server.put("detour", "direct")
        }
    }
}

/** Resolve only after a Direct selector matched, using the validated policy DNS rules. */
private fun addWindowsDirectResolution(route: JSONObject) {
    val rules = route.getJSONArray("rules")
    val hasGlobalResolution = (0 until rules.length()).any { index ->
        val rule = rules.getJSONObject(index)
        rule.optString("action") == "resolve" && rule.keySet() == setOf("action", "server")
    }
    if (hasGlobalResolution) return
    val result = JSONArray()
    var hasFinalDirectRule = false
    for (index in 0 until rules.length()) {
        val rule = rules.getJSONObject(index)
        if (rule.optString("action") == "route" && rule.optString("outbound") == "direct") {
            require(!rule.has("server")) { "A Direct route cannot select a DNS transport." }
            // Resolver follows DNS rules. FakeIP is skipped by sing-box Lookup and dns.final is protected.
            val resolve = JSONObject(rule.toString())
            resolve.remove("outbound")
            resolve.remove("preferred_by")
            resolve.put("action", "resolve")
            result.put(resolve)
            if (rule.keySet() == setOf("action", "outbound")) hasFinalDirectRule = true
        }
        result.put(rule)
    }
    if (route.optString("final") == "direct" && !hasFinalDirectRule) {
        result.put(JSONObject().put("action", "resolve"))
    }
    require(result.length() <= MAX_WINDOWS_POLICY_RULES) { "Windows Direct routing exceeds the policy rule limit." }
    route.put("rules", result)
}
