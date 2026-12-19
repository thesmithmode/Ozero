package ru.ozero.desktop.vpn.routing

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetEntry
import ru.ozero.shared.routingui.RuleSetKind

/** Locates the local binary file of a rule-set; null when it is not available (yet). */
interface RoutingRuleSetFiles {
    fun catalogPath(entry: RuleSetEntry): String?
    fun remotePath(remote: RemoteRuleSet): String?

    object None : RoutingRuleSetFiles {
        override fun catalogPath(entry: RuleSetEntry): String? = null
        override fun remotePath(remote: RemoteRuleSet): String? = null
    }
}

/** Output of [RoutingConfigSingboxCompiler.compile]: the routing-specific pieces of a sing-box config. */
data class CompiledRouting(
    /** Route rules after sniff/hijack-dns, ending with the default route. */
    val routeRules: JSONArray,
    /** `route.rule_set` entries (local binary files). */
    val ruleSets: JSONArray,
    /** `dns.rules` including the final catch-all. */
    val dnsRules: JSONArray,
    /** True when the direct (non-tunnel) DNS server is referenced. */
    val usesDirectDns: Boolean,
    val finalTag: String,
    val finalIsBridge: Boolean,
    /** Enabled groups left out because none of their sources is available locally. */
    val skippedGroups: List<String>,
    /** Rule-sets referenced by enabled groups whose file is missing. */
    val missingRuleSets: List<String>,
)

/**
 * Compiles routing model v3 to sing-box 1.14 route and DNS rules.
 *
 * Order: (bridge resolve) → connectivity-probe pin → one rule per matcher kind of every enabled group in list
 * order → private networks direct → default. DNS is split: names of DIRECT groups (dnsMode AUTO/DIRECT) are
 * answered by the direct resolver with real addresses, the rest by FakeIP; the catch-all follows the default
 * route, so with a DIRECT default unmatched names are resolved directly and never through the engine (N-20).
 */
object RoutingConfigSingboxCompiler {
    private const val MAX_ROUTE_RULES = 1_020

    fun compile(
        config: RoutingConfig,
        activeEngine: DesktopRoutingEngineOutbound,
        engineOutbounds: Map<String, DesktopRoutingEngineOutbound> = emptyMap(),
        files: RoutingRuleSetFiles = RoutingRuleSetFiles.None,
        fakeipServerTag: String,
        directDnsServerTag: String,
        resolveServerTag: String? = null,
        probeHosts: List<String> = emptyList(),
        directAllowed: Boolean = true,
        directOutboundTag: String = DesktopRoutingPolicySingboxCompiler.DEFAULT_DIRECT_OUTBOUND_TAG,
        blockOutboundTag: String = DesktopRoutingPolicySingboxCompiler.DEFAULT_BLOCK_OUTBOUND_TAG,
    ): CompiledRouting {
        val skipped = mutableListOf<String>()
        val missing = linkedSetOf<String>()
        val ruleSetDefinitions = linkedMapOf<String, String>()
        val ruleSetKinds = mutableMapOf<String, RuleSetKind>()

        fun target(action: RoutingGroupAction): DesktopRoutingEngineOutbound = when (action.kind) {
            RoutingGroupActionKind.AUTO -> activeEngine
            RoutingGroupActionKind.ENGINE -> engineOutbounds[action.engineId]
                ?: throw IllegalArgumentException("No sing-box outbound is mapped for the selected engine")
            RoutingGroupActionKind.DIRECT -> {
                require(directAllowed) { DIRECT_UNAVAILABLE }
                DesktopRoutingEngineOutbound(directOutboundTag)
            }
            RoutingGroupActionKind.BLOCK -> DesktopRoutingEngineOutbound(blockOutboundTag)
        }

        val compiledGroups = config.enabledGroups.mapNotNull { group ->
            val tags = resolveRuleSetTags(group, files, missing, ruleSetDefinitions, ruleSetKinds)
            val requiresRuleSet =
                group.sources.ruleSets.isNotEmpty() || group.sources.remoteRuleSets.isNotEmpty()
            val unavailableMatchAllRuleSets = group.matchAll && requiresRuleSet && tags.isEmpty()
            val predicates = predicates(group, tags)
            if (predicates.isEmpty() || unavailableMatchAllRuleSets) {
                skipped += group.id
                null
            } else {
                CompiledGroup(group, predicates, target(group.action))
            }
        }
        val finalTarget = target(config.finalAction)
        val bridgeUsed =
            compiledGroups.any { it.target.isBridge } ||
                finalTarget.isBridge ||
                (probeHosts.isNotEmpty() && activeEngine.isBridge)
        require(!bridgeUsed || resolveServerTag != null) {
            "Bridge routing requires an upstream DNS server tag that resolves FakeIP addresses to real records"
        }

        val routeRules = JSONArray()
        if (bridgeUsed) {
            routeRules.put(JSONObject().put("action", "resolve").put("server", requireNotNull(resolveServerTag)))
        }
        if (probeHosts.isNotEmpty()) {
            routeRules.put(route(JSONObject().put("domain", JSONArray(probeHosts)), activeEngine))
        }
        compiledGroups.forEach { compiled ->
            if (compiled.group.matchAll) {
                routeRules.put(
                    route(
                        JSONObject().apply {
                            compiled.predicates.forEach { (key, value) -> put(key, value) }
                        },
                        compiled.target
                    )
                )
            } else {
                compiled.predicates.forEach { (key, value) ->
                    routeRules.put(route(JSONObject().put(key, value), compiled.target))
                }
            }
        }
        if (config.privateDirect && directAllowed) {
            routeRules.put(
                route(JSONObject().put("ip_is_private", true), DesktopRoutingEngineOutbound(directOutboundTag)),
            )
        }
        routeRules.put(route(JSONObject(), finalTarget))
        require(routeRules.length() <= MAX_ROUTE_RULES) {
            "Routing groups expand beyond the Linux policy router rule limit"
        }

        val dns = buildDnsRules(
            compiledGroups,
            ruleSetKinds,
            config,
            probeHosts,
            fakeipServerTag,
            directDnsServerTag,
            directAllowed,
        )

        val ruleSets = JSONArray(
            ruleSetDefinitions.map { (tag, path) ->
                JSONObject().put("type", "local").put("tag", tag).put("format", "binary").put("path", path)
            },
        )
        return CompiledRouting(
            routeRules = routeRules,
            ruleSets = ruleSets,
            dnsRules = dns.rules,
            usesDirectDns = dns.usesDirectDns,
            finalTag = finalTarget.tag,
            finalIsBridge = finalTarget.isBridge,
            skippedGroups = skipped,
            missingRuleSets = missing.toList(),
        )
    }

    private fun resolveRuleSetTags(
        group: RoutingGroup,
        files: RoutingRuleSetFiles,
        missing: MutableSet<String>,
        ruleSetDefinitions: MutableMap<String, String>,
        ruleSetKinds: MutableMap<String, RuleSetKind>,
    ): List<String> {
        val tags = mutableListOf<String>()
        group.sources.ruleSets.forEach { id ->
            val entry = checkNotNull(RuleSetCatalog.find(id))
            val path = files.catalogPath(entry)
            if (path == null) {
                missing += id
            } else {
                ruleSetDefinitions[entry.tag] = path
                ruleSetKinds[entry.tag] = entry.kind
                tags += entry.tag
            }
        }
        group.sources.remoteRuleSets.forEach { remote ->
            val path = files.remotePath(remote)
            if (path == null) {
                missing += remote.url
            } else {
                ruleSetDefinitions[remote.tag] = path
                ruleSetKinds[remote.tag] = remote.kind
                tags += remote.tag
            }
        }
        return tags
    }

    const val DIRECT_UNAVAILABLE =
        "Direct routing is unavailable on Windows while the full-tunnel kill switch is active. Remove Direct rules or use a tunnel action."

    private val DOMAIN_FIELDS = setOf("domain", "domain_suffix", "domain_keyword", "domain_regex")

    private data class CompiledGroup(
        val group: RoutingGroup,
        val predicates: List<Pair<String, Any>>,
        val target: DesktopRoutingEngineOutbound,
    )

    private data class DnsRulesResult(val rules: JSONArray, val usesDirectDns: Boolean)

    private fun buildDnsRules(
        compiledGroups: List<CompiledGroup>,
        ruleSetKinds: Map<String, RuleSetKind>,
        config: RoutingConfig,
        probeHosts: List<String>,
        fakeipServerTag: String,
        directDnsServerTag: String,
        directAllowed: Boolean,
    ): DnsRulesResult {
        val dnsRules = JSONArray()
        var usesDirectDns = false
        if (probeHosts.isNotEmpty()) {
            dnsRules.put(
                JSONObject().put("domain", JSONArray(probeHosts)).put("action", "route").put("server", fakeipServerTag),
            )
        }
        compiledGroups.forEach { compiled ->
            val domainPredicates = compiled.predicates.filter { (key, value) ->
                key in DOMAIN_FIELDS || key == "rule_set" && (value as JSONArray).length() > 0
            }.map { (key, value) ->
                if (key == "rule_set") {
                    val domainTags = (0 until (value as JSONArray).length()).map(value::getString)
                        .filter { ruleSetKinds[it] == RuleSetKind.DOMAIN }
                    key to JSONArray(domainTags)
                } else {
                    key to value
                }
            }.filter { (_, value) -> value !is JSONArray || value.length() > 0 }
            // An AND group can be decided by DNS only when every predicate is a domain predicate.
            val decidable = domainPredicates.isNotEmpty() &&
                (!compiled.group.matchAll || domainPredicates.size == compiled.predicates.size)
            if (!decidable) return@forEach
            val direct = compiled.group.effectiveDnsMode == RoutingDnsMode.DIRECT && directAllowed
            val server = if (direct) directDnsServerTag else fakeipServerTag
            usesDirectDns = usesDirectDns || direct
            if (compiled.group.matchAll) {
                dnsRules.put(
                    JSONObject().apply {
                        domainPredicates.forEach { (k, v) -> put(k, v) }
                    }.put("action", "route").put("server", server)
                )
            } else {
                domainPredicates.forEach { (k, v) ->
                    dnsRules.put(JSONObject().put(k, v).put("action", "route").put("server", server))
                }
            }
        }
        val finalDirect = config.finalAction.kind == RoutingGroupActionKind.DIRECT && directAllowed
        usesDirectDns = usesDirectDns || finalDirect
        dnsRules.put(
            JSONObject().put("action", "route").put("server", if (finalDirect) directDnsServerTag else fakeipServerTag),
        )
        if (!usesDirectDns) {
            // Without a direct resolver every name goes to FakeIP; keep the single catch-all rule.
            while (dnsRules.length() > 1) dnsRules.remove(0)
        }

        return DnsRulesResult(dnsRules, usesDirectDns)
    }

    private fun route(match: JSONObject, target: DesktopRoutingEngineOutbound): JSONObject {
        match.put("action", "route").put("outbound", target.tag)
        if (target.isBridge) match.put("preferred_by", JSONArray().put(target.tag))
        return match
    }

    /** One (sing-box field, value) pair per non-empty matcher kind of the group. */
    private fun predicates(group: RoutingGroup, ruleSetTags: List<String>): List<Pair<String, Any>> {
        val s = group.sources
        return buildList {
            if (ruleSetTags.isNotEmpty()) add("rule_set" to JSONArray(ruleSetTags))
            if (s.domains.isNotEmpty()) add("domain" to JSONArray(s.domains))
            if (s.domainSuffixes.isNotEmpty()) add("domain_suffix" to JSONArray(s.domainSuffixes))
            if (s.domainKeywords.isNotEmpty()) add("domain_keyword" to JSONArray(s.domainKeywords))
            if (s.domainRegexes.isNotEmpty()) add("domain_regex" to JSONArray(s.domainRegexes))
            if (s.ipCidrs.isNotEmpty()) add("ip_cidr" to JSONArray(s.ipCidrs))
            if (s.ports.isNotEmpty()) add("port" to JSONArray(s.ports))
            if (s.portRanges.isNotEmpty()) add("port_range" to JSONArray(s.portRanges))
            if (s.networks.isNotEmpty()) add("network" to JSONArray(s.networks.map { it.singboxName }))
            if (s.protocols.isNotEmpty()) add("protocol" to JSONArray(s.protocols))
            if (s.processNames.isNotEmpty()) add("process_name" to JSONArray(s.processNames))
            if (s.processPaths.isNotEmpty()) add("process_path" to JSONArray(s.processPaths))
            if (s.userIds.isNotEmpty()) add("user_id" to JSONArray(s.userIds))
        }
    }
}
