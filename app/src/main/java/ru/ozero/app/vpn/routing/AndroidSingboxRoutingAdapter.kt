package ru.ozero.app.vpn.routing

import android.content.Context
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.enginescore.UNKNOWN_ANDROID_PACKAGE
import ru.ozero.enginesingbox.SingboxRoutingAdapter
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routing.RoutingConfigSingboxCompiler
import ru.ozero.shared.routing.RoutingEngineOutbound
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routing.SingboxPolicyDnsRules
import ru.ozero.shared.routing.toSingboxServer
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetKind
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupActionKind
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AndroidSingboxRoutingAdapter @Inject constructor(
    @ApplicationContext context: Context,
) : SingboxRoutingAdapter {
    private val store = AndroidRuleSetStore(File(context.filesDir, "routing-rules"))

    override suspend fun apply(
        json: String,
        routingJson: String,
        ipv6Enabled: Boolean,
        proxyMode: Boolean,
    ): String =
        withContext(Dispatchers.IO) {
            val config = RoutingConfigCodec.fromJson(routingJson)
            validateAndroidRouting(config, proxyMode, Build.VERSION.SDK_INT)
            store.prepare(config)
            applyAndroidRouting(json, config, store, ipv6Enabled, proxyMode)
        }
}

internal fun validateAndroidRouting(config: RoutingConfig, proxyMode: Boolean, sdk: Int) {
    val usesPackages = config.enabledGroups.any { it.sources.processNames.isNotEmpty() }
    require(!usesPackages || (!proxyMode && sdk >= Build.VERSION_CODES.Q)) {
        "Application routing requires Android 10 or newer and a VPN interface"
    }
    require(
        config.finalAction.kind != RoutingGroupActionKind.ENGINE &&
            config.enabledGroups.none { it.action.kind == RoutingGroupActionKind.ENGINE },
    ) {
        "Selecting a different routing engine is unavailable on Android"
    }
}

internal fun applyAndroidRouting(
    json: String,
    config: RoutingConfig,
    files: RoutingRuleSetFiles,
    ipv6Enabled: Boolean,
    proxyMode: Boolean = false,
): String {
    validateAndroidRouting(config, proxyMode, Build.VERSION_CODES.Q)
    val active = RoutingEngineOutbound(PROXY)
    val compiled = RoutingConfigSingboxCompiler.compile(
        config = config,
        activeEngine = active,
        engineOutbounds = mapOf("SINGBOX" to active),
        files = files,
        fakeipServerTag = FAKE_DNS,
        directDnsServerTag = DIRECT_DNS,
        resolveServerTag = TUNNEL_DNS,
        android = true,
    )
    require(compiled.skippedGroups.isEmpty() && compiled.missingRuleSets.isEmpty()) {
        "A required routing group is unavailable"
    }
    val root = JSONObject(json)
    val route = root.getJSONObject("route")
    val dns = root.getJSONObject("dns")
    val outbounds = root.getJSONArray("outbounds")

    val servers = dns.getJSONArray("servers")
    val existingFinal = dns.optString("final")
    val existingTunnelDns = (0 until servers.length()).map(servers::getJSONObject).firstOrNull {
        it.optString("tag") == existingFinal && it.optString("detour") == PROXY
    }
    val tunnelDns = config.dnsProvider.toSingboxServer(TUNNEL_DNS, detour = PROXY)
        ?: existingTunnelDns?.let { JSONObject(it.toString()).put("tag", TUNNEL_DNS) }
        ?: checkNotNull(DnsProvider.QUAD9.toSingboxServer(TUNNEL_DNS, detour = PROXY))
    if (tunnelDns.has("domain_resolver")) {
        servers.put(checkNotNull(DnsProvider.QUAD9.toSingboxServer(BOOTSTRAP_DNS, detour = PROXY)))
        tunnelDns.put("domain_resolver", BOOTSTRAP_DNS)
    }
    servers.put(tunnelDns)
    val tunnelTag = TUNNEL_DNS
    val fake = JSONObject()
        .put("type", "fakeip")
        .put("tag", FAKE_DNS)
        .put("inet4_range", "198.18.0.0/15")
    if (ipv6Enabled) fake.put("inet6_range", "fc00::/18")
    servers.put(fake)
    if (compiled.usesDirectDns) {
        val directDns = if (config.dnsProvider == DnsProvider.ENGINE) {
            JSONObject(tunnelDns.toString()).put("tag", DIRECT_DNS).apply { remove("detour") }
        } else {
            checkNotNull(config.dnsProvider.toSingboxServer(DIRECT_DNS))
        }
        servers.put(directDns)
        dns.put("reverse_mapping", true)
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.getJSONObject(index)
            if (outbound.optString("tag") == "direct") outbound.put("domain_resolver", DIRECT_DNS)
        }
    }
    val dnsRules = SingboxPolicyDnsRules.withQueryTypeGuards(compiled.dnsRules, tunnelTag)
    val guardedDnsRules = if (ipv6Enabled) {
        dnsRules
    } else {
        JSONArray().put(
            JSONObject().put("query_type", "AAAA").put("action", "predefined").put("rcode", "NOERROR"),
        )
            .also { result ->
                for (index in 0 until dnsRules.length()) result.put(dnsRules.getJSONObject(index))
            }
    }
    dns.put("rules", guardedDnsRules).put("final", tunnelTag)
    if (!ipv6Enabled) dns.put("strategy", "ipv4_only")
    val rules = JSONArray()
        .put(JSONObject().put("action", "sniff"))
        .put(JSONObject().put("protocol", JSONArray().put("dns")).put("action", "hijack-dns"))
        .put(JSONObject().put("port", JSONArray().put(53)).put("action", "hijack-dns"))
    val usesPackages = config.enabledGroups.any { it.sources.processNames.isNotEmpty() }
    if (usesPackages) {
        rules.put(
            JSONObject().put("package_name", JSONArray().put(UNKNOWN_ANDROID_PACKAGE)).put("action", "reject"),
        )
    }
    val usesIpRules = config.enabledGroups.any { group ->
        group.sources.ipCidrs.isNotEmpty() ||
            group.sources.ruleSets.any { RuleSetCatalog.find(it)?.kind == RuleSetKind.IP } ||
            group.sources.remoteRuleSets.any { it.kind == RuleSetKind.IP }
    }
    if (usesIpRules || proxyMode) rules.put(JSONObject().put("action", "resolve").put("server", tunnelTag))
    for (index in 0 until compiled.routeRules.length()) {
        val rule = compiled.routeRules.getJSONObject(index)
        // Current sing-box uses the reject action instead of the legacy block outbound.
        if (rule.optString("outbound") == "block") {
            rule.remove("outbound")
            rule.put("action", "reject")
        }
        rules.put(rule)
    }
    // Only the configured proxy servers bootstrap on the physical network.
    for (index in 0 until outbounds.length()) {
        val outbound = outbounds.getJSONObject(index)
        if (outbound.has("server") && outbound.optString("type") !in setOf("direct", "block")) {
            outbound.put("domain_resolver", "dns-local")
        }
    }
    val resolver = if (ipv6Enabled) tunnelTag else JSONObject().put("server", tunnelTag).put("strategy", "ipv4_only")
    route.put("default_domain_resolver", resolver)
        .put("find_process", usesPackages)
        .put("rules", rules)
        .put("final", compiled.finalTag.takeUnless { it == "block" } ?: PROXY)
    if (compiled.ruleSets.length() > 0) route.put("rule_set", compiled.ruleSets)
    return root.toString()
}

private const val PROXY = "proxy"
private const val FAKE_DNS = "ozero-fakeip"
private const val DIRECT_DNS = "ozero-direct-dns"
private const val TUNNEL_DNS = "ozero-tunnel-dns"
private const val BOOTSTRAP_DNS = "ozero-bootstrap-dns"
