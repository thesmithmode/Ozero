package ru.ozero.shared.routing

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

data class RoutingEngineOutbound(val tag: String, val isBridge: Boolean = false) {
    init {
        require(isValidTag(tag)) { "A sing-box outbound tag is invalid" }
    }

    companion object {
        private val TAG = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        fun isValidTag(value: String): Boolean = TAG.matches(value)
    }
}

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
 * Groups are evaluated in order, followed by private networks and the final action. DNS can use the
 * direct resolver only when the matching group can be determined from the DNS question.
 */
object RoutingConfigSingboxCompiler {
    private const val MAX_ROUTE_RULES = 1_020

    fun compile(
        config: RoutingConfig,
        activeEngine: RoutingEngineOutbound,
        engineOutbounds: Map<String, RoutingEngineOutbound> = emptyMap(),
        files: RoutingRuleSetFiles = RoutingRuleSetFiles.None,
        fakeipServerTag: String,
        directDnsServerTag: String,
        resolveServerTag: String? = null,
        probeHosts: List<String> = emptyList(),
        directAllowed: Boolean = true,
        directOutboundTag: String = "direct",
        blockOutboundTag: String = "block",
        android: Boolean = false,
    ): CompiledRouting {
        val missing = linkedSetOf<String>()
        val ruleSetDefinitions = linkedMapOf<String, String>()
        val ruleSetKinds = mutableMapOf<String, RuleSetKind>()

        fun target(action: RoutingGroupAction): RoutingEngineOutbound {
            requireSupportedRoutingAction(action)
            return when (action.kind) {
                RoutingGroupActionKind.AUTO -> activeEngine
                RoutingGroupActionKind.ENGINE -> action.engineId?.let(engineOutbounds::get)
                    ?: throw IllegalArgumentException("No sing-box outbound is mapped for the selected engine")
                RoutingGroupActionKind.DIRECT -> {
                    require(directAllowed) { DIRECT_UNAVAILABLE }
                    RoutingEngineOutbound(directOutboundTag)
                }
                RoutingGroupActionKind.BLOCK -> RoutingEngineOutbound(blockOutboundTag)
            }
        }

        val compiledGroups = config.enabledGroups.map { group ->
            require(!android || (group.sources.processPaths.isEmpty() && group.sources.userIds.isEmpty())) {
                "Process paths and user IDs are unavailable on Android"
            }
            val tags = resolveRuleSetTags(group, files, missing, ruleSetDefinitions, ruleSetKinds)
            require(missing.isEmpty()) { "An enabled routing group requires unavailable rule-sets" }
            val predicates = predicates(group, tags, android)
            require(predicates.isNotEmpty()) { "An enabled routing group has no selectors" }
            CompiledGroup(group, predicates, target(group.action))
        }
        val finalTarget = target(config.finalAction)
        val probeOverride = canOverrideProbe(config, probeHosts, directAllowed)
        val routeRules = buildRouteRules(
            config, compiledGroups, ruleSetKinds, finalTarget, activeEngine, probeHosts,
            RouteEnvironment(directAllowed, directOutboundTag, android, resolveServerTag),
        )

        val dns = buildDnsRules(
            compiledGroups,
            ruleSetKinds,
            config,
            if (probeOverride) probeHosts else emptyList(),
            fakeipServerTag,
            directDnsServerTag,
            resolveServerTag,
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
            skippedGroups = emptyList(),
            missingRuleSets = missing.toList(),
        )
    }

    private fun buildRouteRules(
        config: RoutingConfig,
        compiledGroups: List<CompiledGroup>,
        ruleSetKinds: Map<String, RuleSetKind>,
        finalTarget: RoutingEngineOutbound,
        activeEngine: RoutingEngineOutbound,
        probeHosts: List<String>,
        environment: RouteEnvironment,
    ): JSONArray {
        val probeOverride = canOverrideProbe(config, probeHosts, environment.directAllowed)
        val bridgeUsed = compiledGroups.any { it.target.isBridge } ||
            finalTarget.isBridge ||
            (probeOverride && activeEngine.isBridge)
        val routeRules = JSONArray()
        // FakeIP is restored to a domain before routing. Resolve it before IP predicates
        // (including IP rule-sets) so those predicates can inspect real addresses.
        val hasIpSelectors = hasIpSelectors(compiledGroups, ruleSetKinds)
        val needsIpResolution =
            !environment.android &&
                (
                    (config.privateDirect && environment.directAllowed) ||
                        hasIpSelectors
                )
        if (bridgeUsed || needsIpResolution) {
            require(
                environment.resolveServerTag != null &&
                    RoutingEngineOutbound.isValidTag(environment.resolveServerTag),
            ) {
                "IP and bridge routing require a valid DNS server tag that resolves FakeIP addresses to real records"
            }
            routeRules.put(JSONObject().put("action", "resolve").put("server", environment.resolveServerTag))
        }
        compiledGroups.forEach { compiled ->
            if (compiled.group.matchAll) {
                routeRules.put(route(allMatch(compiled.predicates), compiled.target))
            } else {
                compiled.predicates.forEach { (key, value) ->
                    routeRules.put(route(JSONObject().put(key, value), compiled.target))
                }
            }
        }
        if (config.privateDirect && environment.directAllowed) {
            routeRules.put(
                route(JSONObject().put("ip_is_private", true), RoutingEngineOutbound(environment.directOutboundTag)),
            )
        }
        // A probe may use the active engine only when no user rule or private-network rule matched.
        if (probeOverride) {
            routeRules.put(route(JSONObject().put("domain", JSONArray(probeHosts)), activeEngine))
        }
        routeRules.put(route(JSONObject(), finalTarget))
        require(routeRules.length() <= MAX_ROUTE_RULES) {
            "Routing groups expand beyond the Linux policy router rule limit"
        }

        return routeRules
    }

    private data class RouteEnvironment(
        val directAllowed: Boolean,
        val directOutboundTag: String,
        val android: Boolean,
        val resolveServerTag: String?,
    )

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
                defineRuleSet(entry.tag, path, entry.kind, ruleSetDefinitions, ruleSetKinds)
                tags += entry.tag
            }
        }
        group.sources.remoteRuleSets.forEach { remote ->
            val path = files.remotePath(remote)
            if (path == null) {
                missing += remote.id
            } else {
                defineRuleSet(remote.tag, path, remote.kind, ruleSetDefinitions, ruleSetKinds)
                tags += remote.tag
            }
        }
        return tags
    }

    private fun defineRuleSet(
        tag: String,
        path: String,
        kind: RuleSetKind,
        definitions: MutableMap<String, String>,
        kinds: MutableMap<String, RuleSetKind>,
    ) {
        require(
            (definitions[tag] == null || definitions[tag] == path) &&
                (kinds[tag] == null || kinds[tag] == kind),
        ) { "Rule-set tags must have unique definitions" }
        definitions[tag] = path
        kinds[tag] = kind
    }

    const val DIRECT_UNAVAILABLE =
        "Direct routing is unavailable on Windows while the full-tunnel kill switch is active. Remove Direct rules or use a tunnel action."

    private data class CompiledGroup(
        val group: RoutingGroup,
        val predicates: List<Pair<String, JSONArray>>,
        val target: RoutingEngineOutbound,
    )

    private fun canOverrideProbe(config: RoutingConfig, probeHosts: List<String>, directAllowed: Boolean) =
        probeHosts.isNotEmpty() && config.finalAction.kind == RoutingGroupActionKind.DIRECT && directAllowed

    private fun hasIpSelectors(groups: List<CompiledGroup>, kinds: Map<String, RuleSetKind>): Boolean =
        groups.any { group ->
            group.predicates.any { (key, values) ->
                key == "ip_cidr" ||
                    (
                        key == "rule_set" &&
                            (0 until values.length()).any { index ->
                                val tag = values.getString(index)
                                kinds[tag] == RuleSetKind.IP || tag.startsWith("remote-")
                            }
                        )
            }
        }

    private val DOMAIN_FIELDS = setOf("domain", "domain_suffix", "domain_keyword", "domain_regex")
    private data class DnsRulesResult(val rules: JSONArray, val usesDirectDns: Boolean)

    // User-supplied binary lists are syntax-validated only; their declared kind is not verified.
    private fun isKnownDomainRuleSet(tag: String, kinds: Map<String, RuleSetKind>): Boolean =
        kinds[tag] == RuleSetKind.DOMAIN && !tag.startsWith("remote-")

    private fun domainPredicates(
        compiled: CompiledGroup,
        kinds: Map<String, RuleSetKind>,
    ): List<Pair<String, JSONArray>> = compiled.predicates.mapNotNull { (key, value) ->
        when (key) {
            in DOMAIN_FIELDS -> key to value
            "rule_set" -> {
                val tags = (0 until value.length()).map(value::getString).filter { isKnownDomainRuleSet(it, kinds) }
                if (tags.isEmpty()) null else key to JSONArray(tags)
            }
            else -> null
        }
    }

    private fun fullyDecidable(
        compiled: CompiledGroup,
        domainPredicates: List<Pair<String, JSONArray>>,
        kinds: Map<String, RuleSetKind>,
    ): Boolean = domainPredicates.size == compiled.predicates.size &&
        compiled.predicates.filter { it.first == "rule_set" }.all { (_, tags) ->
            (0 until tags.length()).all { isKnownDomainRuleSet(tags.getString(it), kinds) }
        }

    private fun requireProtectedDnsTag(tag: String?): String {
        require(tag != null && RoutingEngineOutbound.isValidTag(tag)) {
            "Explicit tunnel DNS requires a valid protected DNS server tag"
        }
        return tag
    }

    private fun appendDnsRules(
        rules: JSONArray,
        matchAll: Boolean,
        predicates: List<Pair<String, JSONArray>>,
        server: String,
    ) {
        if (matchAll) {
            rules.put(allMatch(predicates).put("action", "route").put("server", server))
        } else {
            predicates.forEach { (key, value) ->
                rules.put(JSONObject().put(key, value).put("action", "route").put("server", server))
            }
        }
    }

    private fun buildDnsRules(
        compiledGroups: List<CompiledGroup>,
        ruleSetKinds: Map<String, RuleSetKind>,
        config: RoutingConfig,
        probeHosts: List<String>,
        fakeipServerTag: String,
        directDnsServerTag: String,
        resolveServerTag: String?,
        directAllowed: Boolean,
    ): DnsRulesResult {
        val dnsRules = JSONArray()
        var usesDirectDns = false
        var usesExplicitTunnelDns = false
        var allEarlierGroupsDecidable = true
        for (compiled in compiledGroups) {
            val domainPredicates = domainPredicates(compiled, ruleSetKinds)
            val fullyDecidable = fullyDecidable(compiled, domainPredicates, ruleSetKinds)
            // An AND group with non-domain conditions cannot safely select direct DNS.
            val direct = directAllowed &&
                compiled.group.effectiveDnsMode == RoutingDnsMode.DIRECT &&
                (!compiled.group.matchAll || fullyDecidable)
            if (domainPredicates.isNotEmpty() && (!compiled.group.matchAll || fullyDecidable)) {
                val explicitTunnel = compiled.group.dnsMode == RoutingDnsMode.TUNNEL
                val server = when {
                    direct -> directDnsServerTag
                    explicitTunnel -> {
                        usesExplicitTunnelDns = true
                        requireProtectedDnsTag(resolveServerTag)
                    }
                    else -> fakeipServerTag
                }
                appendDnsRules(dnsRules, compiled.group.matchAll, domainPredicates, server)
                usesDirectDns = usesDirectDns || direct
            }
            if (!fullyDecidable) {
                // A later DNS rule could bypass an earlier IP/process/port match.
                allEarlierGroupsDecidable = false
                break
            }
        }
        val finalDirect = allEarlierGroupsDecidable &&
            config.finalAction.kind == RoutingGroupActionKind.DIRECT &&
            directAllowed
        return finishDnsRules(
            dnsRules, finalDirect, probeHosts,
            fakeipServerTag, directDnsServerTag, usesDirectDns, usesExplicitTunnelDns,
        )
    }

    private fun finishDnsRules(
        dnsRules: JSONArray,
        finalDirect: Boolean,
        probeHosts: List<String>,
        fakeipServerTag: String,
        directDnsServerTag: String,
        usesDirectDns: Boolean,
        usesExplicitTunnelDns: Boolean,
    ): DnsRulesResult {
        if (finalDirect && probeHosts.isNotEmpty()) {
            dnsRules.put(
                JSONObject().put("domain", JSONArray(probeHosts)).put("action", "route").put("server", fakeipServerTag),
            )
        }
        val directDnsUsed = usesDirectDns || finalDirect
        dnsRules.put(
            JSONObject().put("action", "route").put("server", if (finalDirect) directDnsServerTag else fakeipServerTag),
        )
        if (!directDnsUsed && !usesExplicitTunnelDns) {
            while (dnsRules.length() > 1) dnsRules.remove(0)
        }
        require(dnsRules.length() <= MAX_ROUTE_RULES) { "DNS rules exceed the policy router limit" }

        return DnsRulesResult(dnsRules, directDnsUsed)
    }

    private fun route(match: JSONObject, target: RoutingEngineOutbound): JSONObject {
        match.put("action", "route").put("outbound", target.tag)
        if (target.isBridge) {
            match.put("preferred_by", JSONArray().put(target.tag))
        }
        return match
    }

    /** One (sing-box field, value) pair per non-empty matcher kind of the group. */
    private fun predicates(
        group: RoutingGroup,
        ruleSetTags: List<String>,
        android: Boolean,
    ): List<Pair<String, JSONArray>> {
        val s = group.sources
        return buildList {
            if (ruleSetTags.isNotEmpty()) add("rule_set" to JSONArray(ruleSetTags))
            if (s.domains.isNotEmpty()) add("domain" to JSONArray(s.domains))
            if (s.domainSuffixes.isNotEmpty()) add("domain_suffix" to JSONArray(s.domainSuffixes))
            if (s.domainKeywords.isNotEmpty()) {
                add("domain_keyword" to JSONArray(s.domainKeywords))
            }
            if (s.domainRegexes.isNotEmpty()) add("domain_regex" to JSONArray(s.domainRegexes))
            if (s.ipCidrs.isNotEmpty()) add("ip_cidr" to JSONArray(s.ipCidrs))
            if (s.ports.isNotEmpty()) add("port" to JSONArray(s.ports))
            if (s.portRanges.isNotEmpty()) add("port_range" to JSONArray(s.portRanges))
            if (s.networks.isNotEmpty()) add("network" to JSONArray(s.networks.map { it.singboxName }))
            if (s.protocols.isNotEmpty()) add("protocol" to JSONArray(s.protocols))
            if (s.processNames.isNotEmpty()) {
                val field = if (android) "package_name" else "process_name"
                add(field to JSONArray(s.processNames))
            }
            if (s.processPaths.isNotEmpty()) add("process_path" to JSONArray(s.processPaths))
            if (s.userIds.isNotEmpty()) add("user_id" to JSONArray(s.userIds))
        }
    }
}

/** sing-box combines domain/IP fields and port/range fields with OR in a default rule. */
private fun allMatch(predicates: List<Pair<String, JSONArray>>): JSONObject {
    val portFields = predicates.filter { it.first == "port" || it.first == "port_range" }
    val rules = predicates.filterNot { it in portFields }
        .map { (key, value) -> JSONObject().put(key, value) }.toMutableList()
    if (portFields.isNotEmpty()) {
        rules += JSONObject().apply {
            portFields.forEach { (key, value) -> put(key, value) }
        }
    }
    return if (rules.size == 1) {
        rules.single()
    } else {
        JSONObject().put("type", "logical").put("mode", "and").put("rules", JSONArray(rules))
    }
}
