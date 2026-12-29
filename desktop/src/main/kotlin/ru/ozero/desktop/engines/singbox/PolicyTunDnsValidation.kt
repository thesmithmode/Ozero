package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.shared.routing.matchesSingboxServer
import ru.ozero.shared.routingui.DnsProvider

internal fun JSONObject.policyInt(key: String): Int? = try {
    (opt(key) as? Number)?.exactSingboxInt()
} catch (_: IllegalArgumentException) {
    null // The caller supplies the field-specific validation error.
}

internal fun isIpv4Literal(address: String): Boolean =
    SingboxDesktopConfigInspector.parseIpv4(address) != null

internal fun hasDirectDns(value: Any?, depth: Int = 0): Boolean = when {
    depth >= 32 && (value is JSONObject || value is JSONArray) -> true
    value is JSONObject -> value.keys().asSequence().any { key ->
        (key == "tag" || key == "server") &&
            value.opt(key) == SingboxPolicyTunConfig.DIRECT_DNS_TAG ||
            hasDirectDns(value.opt(key), depth + 1)
    }
    value is JSONArray -> (0 until value.length()).any { hasDirectDns(value.opt(it), depth + 1) }
    else -> false
}

internal fun validateDnsEndpointProfiles(
    dns: JSONObject,
    serverObjects: List<JSONObject>,
    target: DesktopPolicyTunOutboundTarget,
    realDnsTag: String,
): String {
    val resolveServer = requireNotNull(
        serverObjects.singleOrNull { it.optString("tag") == realDnsTag },
    ) { "The policy configuration requires a protected real-DNS resolver." }
    val dnsServerAddress = resolveServer.optString("server")
    val legacyKeys = setOf("type", "tag", "server", "server_port")
    val validLegacyDns = validLegacyDns(resolveServer, target, dnsServerAddress, legacyKeys)
    val validEnterpriseDns = validEnterpriseDns(resolveServer, target, dnsServerAddress, legacyKeys)
    val validProtectedDoh = !target.enterpriseDns &&
        DnsProvider.entries.any { it.matchesSingboxServer(resolveServer) }
    require(
        (validEnterpriseDns || validLegacyDns || validProtectedDoh) && dns.optString("final") == realDnsTag,
    ) {
        "The policy DNS resolver configuration is invalid."
    }
    val directDns = serverObjects.singleOrNull { it.optString("tag") == SingboxPolicyTunConfig.DIRECT_DNS_TAG }
    val operaDefaultDns = usesOperaEngineDns(target) &&
        DnsProvider.CLOUDFLARE.matchesSingboxServer(resolveServer)
    require(!target.enterpriseDns || (directDns == null && !hasDirectDns(dns))) {
        "Enterprise DNS cannot use direct resolvers."
    }
    if (directDns != null) {
        validateDirectDnsProfile(directDns, resolveServer, validLegacyDns || operaDefaultDns, legacyKeys)
    }
    require(
        serverObjects.all {
            it.optString("tag") in setOf(
                SingboxPolicyTunConfig.FAKEIP_DNS_TAG,
                realDnsTag,
                SingboxPolicyTunConfig.DIRECT_DNS_TAG,
            )
        } &&
            (serverObjects.size == 2 || directDns != null),
    ) {
        "The policy DNS server tags are invalid."
    }
    require(protectedResolver(resolveServer, target)) {
        "Real-DNS resolution must use the active protected engine, never physical direct egress."
    }
    return dnsServerAddress
}

private fun validEnterpriseDns(
    resolveServer: JSONObject,
    target: DesktopPolicyTunOutboundTarget,
    dnsServerAddress: String,
    legacyKeys: Set<String>,
): Boolean = target.enterpriseDns &&
    resolveServer.keySet() == legacyKeys + "detour" &&
    resolveServer.optString("type") == "tcp" &&
    dnsServerAddress == ENTERPRISE_DNS_ADDRESS &&
    resolveServer.policyInt("server_port") == 53 &&
    resolveServer.optString("detour") == "engine"

private fun protectedResolver(resolveServer: JSONObject, target: DesktopPolicyTunOutboundTarget): Boolean {
    val activeBridgeInterface = target.interfaceName?.takeIf { target.isBridge }
    return if (resolveServer.has("bind_interface")) {
        activeBridgeInterface != null &&
            resolveServer.optString("bind_interface") == activeBridgeInterface &&
            !resolveServer.has("detour")
    } else {
        !target.isBridge && resolveServer.optString("detour") == "engine"
    }
}

private fun validateDirectDnsProfile(
    directDns: JSONObject,
    resolveServer: JSONObject,
    validLegacyDns: Boolean,
    legacyKeys: Set<String>,
) {
    val validDirectDoh = DnsProvider.entries.any {
        it.matchesSingboxServer(resolveServer) && it.matchesSingboxServer(directDns)
    }
    val directUdp = directDns.keySet() == legacyKeys && directDns.optString("type") == "udp"
    val validDirectLegacy = validLegacyDns &&
        directUdp &&
        isIpv4Literal(directDns.optString("server")) &&
        directDns.policyInt("server_port") == 53
    require(
        !directDns.has("detour") &&
            !directDns.has("bind_interface") &&
            (validDirectDoh || validDirectLegacy),
    ) {
        "The direct DNS resolver configuration is invalid."
    }
}

private fun validLegacyDns(
    resolveServer: JSONObject,
    target: DesktopPolicyTunOutboundTarget,
    dnsServerAddress: String,
    legacyKeys: Set<String>,
): Boolean {
    val dialKey = if (resolveServer.has("bind_interface")) "bind_interface" else "detour"
    return !target.enterpriseDns &&
        resolveServer.keySet() == legacyKeys + dialKey &&
        resolveServer.optString("type") == "udp" &&
        isIpv4Literal(dnsServerAddress) &&
        resolveServer.policyInt("server_port") == 53
}
