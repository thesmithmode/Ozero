package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.shared.routing.SingboxPolicyDnsRules
import ru.ozero.shared.routing.toSingboxServer
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig

internal const val ENTERPRISE_DNS_ADDRESS = "203.0.113.53"

internal fun usesOperaEngineDns(target: DesktopPolicyTunOutboundTarget): Boolean =
    !target.isBridge && target.engineId.equals("opera", ignoreCase = true)

private fun operaEngineDns(tag: String): JSONObject =
    checkNotNull(DnsProvider.CLOUDFLARE.toSingboxServer(tag, detour = "engine"))

private fun enterpriseDns(tag: String): JSONObject = JSONObject()
    .put("type", "tcp")
    .put("tag", tag)
    .put("server", ENTERPRISE_DNS_ADDRESS)
    .put("server_port", 53)
    .put("detour", "engine")

internal fun buildLegacyDns(
    activeTarget: DesktopPolicyTunOutboundTarget,
    dnsServerAddress: String,
    realDnsTag: String,
    tagsByEngineId: Map<String, String>,
    effectiveIpv6Enabled: Boolean,
): JSONObject {
    val dns = JSONObject()
        .put(
            "servers",
            JSONArray()
                .put(
                    JSONObject()
                        .put("type", "fakeip")
                        .put("tag", "ozero-fakeip")
                        // sing-box 1.12+ rejects a fakeip server without a range.
                        .put("inet4_range", SingboxPolicyTunConfig.FAKEIP_INET4_RANGE)
                        .put("inet6_range", SingboxPolicyTunConfig.FAKEIP_INET6_RANGE),
                )
        )
        .put(
            "rules",
            JSONArray()
                .put(JSONObject().put("action", "route").put("server", "ozero-fakeip"))
        )
    // Both the default DNS server and domain resolver use the active engine.
    val realDns = if (activeTarget.enterpriseDns) {
        enterpriseDns(realDnsTag)
    } else if (usesOperaEngineDns(activeTarget) && dnsServerAddress == SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS) {
        operaEngineDns(realDnsTag)
    } else {
        JSONObject()
            .put("type", "udp")
            .put("tag", realDnsTag)
            .put("server", dnsServerAddress)
            .put("server_port", 53)
            .apply {
                // A Bridge outbound cannot dial DNS sockets; bind the active tunnel interface.
                val bridgeInterface = activeTarget.interfaceName
                if (activeTarget.isBridge && bridgeInterface != null) {
                    put("bind_interface", bridgeInterface)
                } else {
                    put("detour", tagsByEngineId.getValue(activeTarget.engineId))
                }
            }
    }
    dns.getJSONArray("servers").put(realDns)
    dns.put("final", realDnsTag)
    dns.put("reverse_mapping", true)
    dns.put("rules", SingboxPolicyDnsRules.withQueryTypeGuards(dns.getJSONArray("rules"), realDnsTag))
    configureIpv4Dns(dns, effectiveIpv6Enabled)
    return dns
}

internal fun buildRealDns(
    config: RoutingConfig,
    activeTarget: DesktopPolicyTunOutboundTarget,
    dnsServerAddress: String,
    realDnsTag: String,
    tagsByEngineId: Map<String, String>,
): JSONObject {
    return if (activeTarget.enterpriseDns) {
        enterpriseDns(realDnsTag)
    } else if (
        config.dnsProvider == DnsProvider.ENGINE &&
        usesOperaEngineDns(activeTarget) &&
        dnsServerAddress == SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS
    ) {
        operaEngineDns(realDnsTag)
    } else {
        config.dnsProvider.toSingboxServer(
            realDnsTag,
            detour = if (activeTarget.isBridge) null else tagsByEngineId.getValue(activeTarget.engineId),
            bindInterface = activeTarget.interfaceName.takeIf { activeTarget.isBridge },
        ) ?: JSONObject()
            .put("type", "udp")
            .put("tag", realDnsTag)
            .put("server", dnsServerAddress)
            .put("server_port", 53)
            .apply {
                if (activeTarget.isBridge) {
                    put("bind_interface", activeTarget.interfaceName)
                } else {
                    put("detour", tagsByEngineId.getValue(activeTarget.engineId))
                }
            }
    }
}

internal fun configureIpv4Dns(dns: JSONObject, ipv6Enabled: Boolean) {
    if (ipv6Enabled) return
    val existing = dns.getJSONArray("rules")
    val rules = JSONArray().put(
        JSONObject()
            .put("query_type", JSONArray().put("AAAA"))
            .put("action", "predefined")
            .put("rcode", "NOERROR"),
    )
    for (index in 0 until existing.length()) rules.put(existing.getJSONObject(index))
    dns.put("strategy", "ipv4_only").put("rules", rules)
}
