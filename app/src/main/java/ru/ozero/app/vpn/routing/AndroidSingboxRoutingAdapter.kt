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
    require(config.enabledGroups.all { group -> group.sources.processNames.all(ANDROID_PACKAGE_NAME::matches) }) {
        "Application routing contains an invalid package name"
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
    configureAndroidDns(dns, outbounds, config, compiled.usesDirectDns, compiled.dnsRules, ipv6Enabled)
    val rules = androidRouteRules(config, compiled.routeRules, ipv6Enabled, outbounds)
    val usesPackages = config.enabledGroups.any { it.sources.processNames.isNotEmpty() }
    val resolver = if (ipv6Enabled) TUNNEL_DNS else JSONObject().put("server", TUNNEL_DNS).put("strategy", "ipv4_only")
    route.put("default_domain_resolver", resolver)
        .put("find_process", usesPackages)
        .put("rules", rules)
        .put("final", compiled.finalTag.takeUnless { it == "block" } ?: PROXY)
    if (compiled.ruleSets.length() > 0) route.put("rule_set", compiled.ruleSets)
    return root.toString()
}

private fun configureAndroidDns(
    dns: JSONObject,
    outbounds: JSONArray,
    config: RoutingConfig,
    usesDirectDns: Boolean,
    compiledDnsRules: JSONArray,
    ipv6Enabled: Boolean,
) {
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
    val fake = JSONObject()
        .put("type", "fakeip")
        .put("tag", FAKE_DNS)
        .put("inet4_range", "198.18.0.0/15")
    if (ipv6Enabled) fake.put("inet6_range", "fc00::/18")
    servers.put(fake)
    // Explicit tunnel DNS can return real addresses for domain-based rules.
    dns.put("reverse_mapping", true)
    if (usesDirectDns) {
        val directDns = if (config.dnsProvider == DnsProvider.ENGINE) {
            JSONObject(tunnelDns.toString()).put("tag", DIRECT_DNS).apply { remove("detour") }
        } else {
            checkNotNull(config.dnsProvider.toSingboxServer(DIRECT_DNS))
        }
        servers.put(directDns)
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.getJSONObject(index)
            if (outbound.optString("tag") == "direct") outbound.put("domain_resolver", DIRECT_DNS)
        }
    }
    val dnsRules = SingboxPolicyDnsRules.withQueryTypeGuards(compiledDnsRules, TUNNEL_DNS)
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
    dns.put("rules", guardedDnsRules).put("final", TUNNEL_DNS)
    if (!ipv6Enabled) dns.put("strategy", "ipv4_only")
}

private fun androidRouteRules(
    config: RoutingConfig,
    routeRules: JSONArray,
    ipv6Enabled: Boolean,
    outbounds: JSONArray,
): JSONArray {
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
    if (!ipv6Enabled) {
        // Proxy sessions can receive IPv6 literals even when Android has no IPv6 VPN route.
        rules.put(JSONObject().put("ip_cidr", JSONArray().put("::/0")).put("action", "reject"))
    }
    val ipRuleSets = config.enabledGroups.flatMap { group ->
        group.sources.ruleSets.mapNotNull { id ->
            RuleSetCatalog.find(id)?.takeIf { it.kind == RuleSetKind.IP }?.tag
        } +
            group.sources.remoteRuleSets.filter { it.kind == RuleSetKind.IP }.map { it.tag }
    }.toSet()
    var resolved = false
    for (index in 0 until routeRules.length()) {
        val rule = routeRules.getJSONObject(index)
        if (!resolved && needsAddressResolution(rule, ipRuleSets)) {
            val resolve = JSONObject().put("action", "resolve").put("server", TUNNEL_DNS)
            if (!ipv6Enabled) resolve.put("strategy", "ipv4_only")
            rules.put(resolve)
            resolved = true
        }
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
            val bootstrap = if (ipv6Enabled) {
                "dns-local"
            } else {
                JSONObject().put("server", "dns-local").put("strategy", "ipv4_only")
            }
            outbound.put("domain_resolver", bootstrap)
        }
    }
    return rules
}

/** FakeIP destinations must be resolved before IP predicates, including the private-network rule. */
private fun needsAddressResolution(rule: JSONObject, ipRuleSets: Set<String>): Boolean {
    if (rule.has("ip_cidr") || rule.has("ip_is_private")) return true
    val tags = rule.optJSONArray("rule_set")
    if (tags != null && (0 until tags.length()).any { tags.optString(it) in ipRuleSets }) return true
    val children = rule.optJSONArray("rules") ?: return false
    return (0 until children.length()).any { needsAddressResolution(children.getJSONObject(it), ipRuleSets) }
}

private const val PROXY = "proxy"
private const val FAKE_DNS = "ozero-fakeip"
private const val DIRECT_DNS = "ozero-direct-dns"
private const val TUNNEL_DNS = "ozero-tunnel-dns"
private const val BOOTSTRAP_DNS = "ozero-bootstrap-dns"
private val ANDROID_PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")
