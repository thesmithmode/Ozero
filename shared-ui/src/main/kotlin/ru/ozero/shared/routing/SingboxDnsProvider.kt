package ru.ozero.shared.routing

import org.json.JSONObject
import ru.ozero.shared.routingui.DnsProvider

/**
 * Numeric bootstrap addresses avoid system DNS and recursive resolution. TLS verifies the provider
 * name. An engine resolver must specify exactly one protected dial path.
 */
fun DnsProvider.toSingboxServer(
    tag: String,
    detour: String? = null,
    bindInterface: String? = null,
): JSONObject? {
    require(detour == null || bindInterface == null) { "A DNS server cannot use two dial paths" }
    val address = bootstrapAddress ?: return null
    val name = checkNotNull(tlsName)
    return JSONObject()
        .put("type", "https")
        .put("tag", tag)
        .put("server", address)
        .put("server_port", 443)
        .put("path", "/dns-query")
        .put("tls", JSONObject().put("enabled", true).put("server_name", name))
        .apply {
            detour?.let { put("detour", it) }
            bindInterface?.let { put("bind_interface", it) }
        }
}

/** Match only the supported HTTPS endpoints, with certificate verification enabled. */
fun DnsProvider.matchesSingboxServer(server: JSONObject): Boolean {
    if (this == DnsProvider.ENGINE) return false
    val tls = server.optJSONObject("tls") ?: return false
    val port = server.opt("server_port") as? Number ?: return false
    val allowed = setOf("type", "tag", "server", "server_port", "path", "tls", "detour", "bind_interface")
    return server.keys().asSequence().toSet().all { it in allowed } &&
        !(server.has("detour") && server.has("bind_interface")) &&
        server.optString("type") == "https" &&
        server.optString("server") == bootstrapAddress &&
        port.toDouble() == 443.0 &&
        server.optString("path") == "/dns-query" &&
        tls.keys().asSequence().toSet() == setOf("enabled", "server_name") &&
        tls.opt("enabled") == true &&
        tls.optString("server_name") == tlsName
}
