package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.routing.isMarkedStandaloneByeDpi
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingEngineOutbound
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicySingboxCompiler
import ru.ozero.desktop.vpn.routing.DesktopRoutingProxyTarget
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import ru.ozero.desktop.vpn.routing.RoutingConfigSingboxCompiler
import ru.ozero.desktop.vpn.routing.RoutingRuleSetFiles
import ru.ozero.shared.routing.matchesSingboxServer
import ru.ozero.shared.routing.SingboxPolicyDnsRules
import ru.ozero.shared.routing.toSingboxServer
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig

private fun JSONObject.policyInt(key: String): Int? = try {
    (opt(key) as? Number)?.exactSingboxInt()
} catch (_: IllegalArgumentException) {
    null // The caller supplies the field-specific validation error.
}

private fun usesOperaEngineDns(target: DesktopPolicyTunOutboundTarget): Boolean =
    !target.isBridge && target.engineId.equals("opera", ignoreCase = true)

private fun operaEngineDns(tag: String): JSONObject =
    checkNotNull(DnsProvider.CLOUDFLARE.toSingboxServer(tag, detour = "engine"))

private const val WINDOWS_WARP_HEV_ATTACHMENT_UNSUPPORTED =
    "Windows policy routing with WARP selected requires a service-owned HEV attachment to the active WARP lease; " +
        "this attachment is not available yet. Stop the WARP lease or remove WARP from the active policy targets."

private data class PolicyAddressFamilies(val tunnelIpv6: Boolean, val upstreamIpv6: Boolean)

private data class PolicyWindowsRequirements(val warpAttachment: Boolean, val direct: Boolean)

private data class PolicyParentLeases(
    val single: String?,
    val grouped: List<String>,
    val byeDpi: String?,
)

/** Runtime-only credentials for the authenticated, service-owned Windows Direct listener. */
internal data class WindowsDirectSocksEndpoint(val port: Int, val credentials: SocksCredentials) {
    init {
        require(port in 1..65_535) { "The Windows Direct SOCKS port is invalid." }
    }
}

/** Redacted, structurally validated config for the helper-owned desktop policy TUN. */
internal class SingboxPolicyTunConfig private constructor(
    val interfaceName: String,
    val addresses: List<String>,
    val mtu: Int,
    val upstreamHosts: List<String>,
    private val parentLeases: PolicyParentLeases,
    val permittedEgressInterfaces: List<String>,
    val bridgeRouteTables: List<Int>,
    val warpTelegramRoutes: List<WarpTelegramRoute>,
    val bypassLan: Boolean,
    private val addressFamilies: PolicyAddressFamilies,
    val dnsServerAddress: String,
    private val windowsRequirements: PolicyWindowsRequirements,
    internal val sourceJson: String,
) {
    internal val requiresWindowsWarpHevAttachment: Boolean get() = windowsRequirements.warpAttachment
    internal val requiresWindowsDirect: Boolean get() = windowsRequirements.direct
    val parentHelperLeaseId: String? get() = parentLeases.single
    val groupedParentHelperLeaseIds: List<String> get() = parentLeases.grouped
    val linuxByeDpiLeaseId: String? get() = parentLeases.byeDpi
    val ipv6Enabled: Boolean get() = addressFamilies.tunnelIpv6
    val upstreamIpv6Enabled: Boolean get() = addressFamilies.upstreamIpv6

    override fun toString(): String =
        "SingboxPolicyTunConfig(interfaceName=$interfaceName, upstreamHosts=${upstreamHosts.size})"

    companion object {
        const val MAX_CONFIG_BYTES = 2 * 1024 * 1024
        const val RESOLVE_DNS_TAG = "ozero-policy-dns"
        const val RESOLVE_DNS_ADDRESS = "1.1.1.1"
        const val ENGINE_DNS_TAG = "ozero-engine-dns"
        const val FAKEIP_INET4_RANGE = "198.18.0.0/15"
        const val FAKEIP_INET6_RANGE = "fc00::/18"
        private val POLICY_TAGS = setOf("engine", "direct", "block")
        const val FAKEIP_DNS_TAG = "ozero-fakeip"
        const val DIRECT_DNS_TAG = "ozero-direct-dns"

        /** Resolver for DIRECT traffic; it is dialled over physical egress, never through an engine. */
        const val DIRECT_DNS_ADDRESS = "77.88.8.8"

        /**
         * Builds the policy TUN config from routing model v3 (Karing-style groups, rule-sets, split DNS).
         * Missing rule-set files prevent starting the policy.
         */
        fun build(
            config: RoutingConfig,
            activeTarget: DesktopPolicyTunOutboundTarget,
            availableTargets: List<DesktopPolicyTunOutboundTarget> = listOf(activeTarget),
            ipv6Enabled: Boolean = true,
            dnsServerAddress: String = RESOLVE_DNS_ADDRESS,
            ruleSetFiles: RoutingRuleSetFiles = ru.ozero.shared.routing.RoutingRuleSetFiles.None,
            probeHosts: List<String> = emptyList(),
            directDnsAddress: String = DIRECT_DNS_ADDRESS,
            allowWindowsDirect: Boolean = false,
        ): String = buildRoutingConfig(
            config, activeTarget, availableTargets, ipv6Enabled, dnsServerAddress, ruleSetFiles, probeHosts,
            directDnsAddress, allowWindowsDirect,
        )

        fun build(
            policy: DesktopRoutingPolicy,
            activeTarget: DesktopPolicyTunOutboundTarget,
            availableTargets: List<DesktopPolicyTunOutboundTarget> = listOf(activeTarget),
            ipv6Enabled: Boolean = true,
            dnsServerAddress: String = RESOLVE_DNS_ADDRESS,
            allowWindowsDirect: Boolean = false,
        ): String {
            require(isIpv4Literal(dnsServerAddress)) { "The policy DNS resolver must be an IPv4 address." }
            require(!activeTarget.isBridge || activeTarget.interfaceName != null) {
                "The active bridge must provide its protected DNS interface."
            }
            val targets = normalizeTargets(activeTarget, availableTargets)
            require(!isWindowsHost() || policy.rules.none(::usesWindowsProcessSelector)) {
                WINDOWS_PROCESS_SELECTOR_UNSUPPORTED
            }
            targets.forEach(::requirePolicyTargetUpstreams)
            require(!isWindowsHost() || allowWindowsDirect || !usesDirect(policy)) {
                "Direct routing is unavailable on Windows while the full-tunnel kill switch is active. Remove Direct rules or use a tunnel action."
            }
            val tagsByEngineId = targets.associate { target ->
                target.engineId to
                    if (target.engineId == activeTarget.engineId) "engine" else targetTag(target.engineId)
            }
            val engineOutbounds = targets.associate { target ->
                target.engineId to
                    DesktopRoutingEngineOutbound(tagsByEngineId.getValue(target.engineId), isBridge = target.isBridge)
            }
            val usesBridge = activeTarget.isBridge ||
                (policy.rules.filter { it.enabled }.mapNotNull { it.engineId } + listOfNotNull(policy.defaultEngineId))
                    .any { engineOutbounds[it]?.isBridge == true }
            val realDnsTag = if (usesBridge) RESOLVE_DNS_TAG else ENGINE_DNS_TAG
            val outbounds = targetOutbounds(targets, tagsByEngineId)
            val routeRules = withNumericByeDpiResolution(
                DesktopRoutingPolicySingboxCompiler.compile(
                    policy = policy,
                    activeEngine = engineOutbounds.getValue(activeTarget.engineId),
                    engineOutbounds = engineOutbounds,
                    resolveServerTag = realDnsTag,
                ),
                tagsByEngineId["byedpi"], realDnsTag,
            )
            val finalTag = when (policy.defaultAction) {
                DesktopRoutingAction.ENGINE -> policy.defaultEngineId?.let(tagsByEngineId::get) ?: "engine"
                DesktopRoutingAction.DIRECT -> "direct"
                DesktopRoutingAction.BLOCK -> "block"
            }
            val usedTags = compiledOutboundTags(routeRules) + finalTag
            val effectiveTags = usedTags + "engine"
            val usedBridge = activeTarget.isBridge ||
                targets.any { it.isBridge && tagsByEngineId.getValue(it.engineId) in usedTags }
            val effectiveIpv6Enabled = ipv6Enabled && supportsIpv6(effectiveTags, tagsByEngineId, targets)
            val dns = buildLegacyDns(activeTarget, dnsServerAddress, realDnsTag, tagsByEngineId, effectiveIpv6Enabled)
            val rules = JSONArray()
            if (!usedBridge) rules.put(JSONObject().put("action", "sniff"))
            rules.put(
                JSONObject()
                    .put("protocol", JSONArray().put("dns"))
                    .put("action", "hijack-dns"),
            )
            rules.put(
                JSONObject()
                    .put("port", JSONArray().put(53))
                    .put("action", "hijack-dns")
            )
            for (index in 0 until routeRules.length()) rules.put(routeRules.getJSONObject(index))
            return JSONObject()
                .put("log", JSONObject().put("level", "warn"))
                .put("dns", dns)
                .put(
                    "inbounds",
                    JSONArray().put(
                        JSONObject()
                            .put("type", "tun")
                            .put("interface_name", RoutePlan.SINGBOX_LINUX_INTERFACE)
                            .put("address", JSONArray(tunAddresses(effectiveIpv6Enabled)))
                            .put("mtu", RoutePlan.SINGBOX_TUN_MTU)
                            .put("auto_route", false)
                            .put("strict_route", true)
                            .put("stack", "mixed")
                    )
                )
                .put(
                    "outbounds",
                    outbounds
                        .put(JSONObject().put("type", "direct").put("tag", "direct"))
                        .put(JSONObject().put("type", "block").put("tag", "block"))
                )
                .put(
                    "route",
                    JSONObject()
                        .put("find_process", true)
                        .put("auto_detect_interface", true)
                        .put("default_domain_resolver", realDnsTag)
                        .put("final", finalTag)
                        .put("rules", rules)
                )
                .toString()
        }

        private fun buildLegacyDns(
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
                                .put("inet4_range", FAKEIP_INET4_RANGE)
                                .put("inet6_range", FAKEIP_INET6_RANGE),
                        )
                )
                .put(
                    "rules",
                    JSONArray()
                        .put(JSONObject().put("action", "route").put("server", "ozero-fakeip"))
                )
            // sing-box 1.14 needs a real (non-fakeip) default DNS server and an explicit
            // domain resolver. Both go through the active engine, never physical egress.
            val realDns = if (activeTarget.enterpriseDns) {
                enterpriseDns(realDnsTag)
            } else if (usesOperaEngineDns(activeTarget) && dnsServerAddress == RESOLVE_DNS_ADDRESS) {
                operaEngineDns(realDnsTag)
            } else {
                JSONObject()
                    .put("type", "udp")
                    .put("tag", realDnsTag)
                    .put("server", dnsServerAddress)
                    .put("server_port", 53)
                    .apply {
                        // A Bridge outbound carries only L3 packets and cannot dial DNS sockets;
                        // pin the resolver socket to the active tunnel interface instead.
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

        private data class PolicyOutboundAdmission(
            val targets: List<DesktopPolicyTunOutboundTarget>,
            val expectedTargets: Map<String, DesktopPolicyTunOutboundTarget>,
            val bridgeTags: Set<String>,
            val outbounds: JSONArray,
            val tags: Map<String, JSONObject>,
        )

        private data class PolicyRouteAdmission(
            val route: JSONObject,
            val usedBridge: Boolean,
            val effectiveTags: Set<String>,
            val effectiveIpv6Enabled: Boolean,
            val usesWarpBridge: Boolean,
        )

        private data class PolicyDnsAdmission(val dnsServerAddress: String, val requiresDirect: Boolean)

        private fun readPolicyTun(sourceJson: String): Pair<JSONObject, List<String>> {
            require(sourceJson.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES) {
                "sing-box policy TUN configuration exceeds the size limit."
            }
            require(sourceJson.isNotBlank()) { "sing-box policy TUN configuration is empty." }
            val root = try {
                JSONObject(sourceJson)
            } catch (_: JSONException) {
                throw IllegalArgumentException("sing-box policy TUN configuration is not valid JSON.")
            }
            val log = requireNotNull(root.optJSONObject("log")) {
                "sing-box policy TUN log settings are required."
            }
            require(
                log.length() == 1 && log.opt("level") is String && log.optString("level") in setOf("warn", "error"),
            ) {
                "sing-box policy TUN log settings are invalid."
            }
            val inbounds = requireNotNull(root.optJSONArray("inbounds")) {
                "sing-box policy TUN configuration must contain inbounds."
            }
            require(inbounds.length() == 1) { "sing-box policy TUN configuration must contain exactly one inbound." }
            val inbound = requireNotNull(inbounds.optJSONObject(0)) { "sing-box TUN inbound is invalid." }
            require(inbound.opt("type") == "tun") { "sing-box policy TUN configuration must use a TUN inbound." }
            val interfaceName = inbound.optString("interface_name")
            require(interfaceName == RoutePlan.SINGBOX_LINUX_INTERFACE) {
                "sing-box TUN interface_name must use the reserved Ozero policy interface."
            }
            val addressesJson = requireNotNull(inbound.optJSONArray("address")) {
                "sing-box TUN address must be an array."
            }
            val addresses = (0 until addressesJson.length()).map { addressesJson.getString(it) }
            require(addresses == tunAddresses(true) || addresses == tunAddresses(false)) {
                "sing-box TUN addresses must match the helper-owned policy interface."
            }
            val mtuValue = requireNotNull(inbound.opt("mtu") as? Number) { "sing-box TUN MTU must be explicit." }
            require(mtuValue.exactSingboxInt() == RoutePlan.SINGBOX_TUN_MTU) {
                "sing-box TUN MTU must match the helper-owned policy interface."
            }
            require(inbound.opt("auto_route") == false) {
                "sing-box auto_route must be disabled while Ozero owns system routes."
            }
            require(inbound.opt("strict_route") == true) { "sing-box policy TUN must enable strict_route." }

            return root to addresses
        }

        private fun validatePolicyOutbounds(
            root: JSONObject,
            target: DesktopPolicyTunOutboundTarget,
            availableTargets: List<DesktopPolicyTunOutboundTarget>,
        ): PolicyOutboundAdmission {
            val targets = normalizeTargets(target, availableTargets)
            val expectedTargets = targets.associateBy {
                if (it.engineId == target.engineId) "engine" else targetTag(it.engineId)
            }
            val bridgeTags = expectedTargets.filterValues(DesktopPolicyTunOutboundTarget::isBridge).keys
            val outbounds = root.optJSONArray("outbounds")
                ?: throw IllegalArgumentException("sing-box policy TUN configuration must contain outbounds.")
            require(outbounds.length() in POLICY_TAGS.size..64) {
                "sing-box policy TUN configuration must contain a bounded outbound list."
            }
            val tags = linkedMapOf<String, JSONObject>()
            val validatedTargets = mutableSetOf<String>()
            for (index in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(index)
                    ?: throw IllegalArgumentException("sing-box outbound entries must be objects.")
                val type = outbound.optString("type")
                val tag = outbound.optString("tag")
                require(type.isNotBlank() && tag.isNotBlank() && tag == tag.trim()) {
                    "sing-box outbound type and tag must be explicit."
                }
                require(tags.putIfAbsent(tag, outbound) == null) { "sing-box outbound tags must be unique." }
                val expectedTarget = expectedTargets[tag]
                require(expectedTarget != null || tag == "direct" || tag == "block") {
                    "Policy outbounds must belong to a selected engine or a reserved action."
                }
                if (expectedTarget != null) {
                    validatePolicyEngineOutbound(outbound, expectedTarget, bridgeTags.indexOf(tag))
                    validatedTargets += tag
                }
            }
            require(tags.keys.containsAll(POLICY_TAGS)) { "Policy outbounds must include engine, direct, and block." }
            require(tags.getValue("engine").optString("type") !in setOf("direct", "block")) {
                "sing-box engine outbound must not be direct or block."
            }
            require(
                tags.getValue("direct").optString("type") == "direct" &&
                    tags.getValue("direct").keySet() == setOf("type", "tag"),
            ) {
                "The direct policy outbound must use the unmodified direct type."
            }
            require(tags.getValue("block").optString("type") == "block") {
                "The block policy outbound must use the block type."
            }
            require(validatedTargets.containsAll(expectedTargets.keys)) {
                "Every live policy engine must have a bound sing-box outbound."
            }

            return PolicyOutboundAdmission(targets, expectedTargets, bridgeTags, outbounds, tags)
        }

        private fun validatePolicyEngineOutbound(
            outbound: JSONObject,
            expectedTarget: DesktopPolicyTunOutboundTarget,
            expectedIndex: Int,
        ) {
            val type = outbound.optString("type")
            require(!outbound.has("detour")) {
                "A policy engine outbound must not override its selected connection."
            }
            if (expectedTarget.isBridge) {
                require(type == "bridge" && outbound.optString("interface") == expectedTarget.interfaceName) {
                    "The engine bridge outbound does not match the selected target interface."
                }
                require(
                    outbound.policyInt("iproute2_table_index") == BRIDGE_TABLE_INDEX_BASE + expectedIndex &&
                        outbound.policyInt("iproute2_rule_index") == BRIDGE_RULE_INDEX_BASE + expectedIndex * 2
                ) { "The engine bridge route table or rule index is outside the Ozero reserved range." }
            } else {
                require(type == "socks") {
                    "The desktop policy engine outbound must target a local SOCKS engine session."
                }
                val host = outbound.opt("server") as? String
                    ?: throw IllegalArgumentException(
                        "The engine outbound must have an explicit loopback server.",
                    )
                val portValue = outbound.opt("server_port") as? Number
                    ?: throw IllegalArgumentException("The engine outbound port must be explicit.")
                require(
                    host == expectedTarget.host && portValue.exactSingboxInt() == expectedTarget.port,
                ) {
                    "The engine outbound does not match the selected desktop proxy session."
                }
                require(host == "127.0.0.1" || host == "::1") {
                    "The engine outbound must use a loopback SOCKS endpoint."
                }
                val expectedOutbound = expectedTarget.outboundJson()
                require(
                    outbound.opt("username") == expectedOutbound.opt("username") &&
                        outbound.opt("password") == expectedOutbound.opt("password") &&
                        outbound.opt("version") == expectedOutbound.opt("version")
                ) { "The engine outbound authentication does not match the selected proxy session." }
            }
        }

        private fun validatePolicyRoutes(
            root: JSONObject,
            target: DesktopPolicyTunOutboundTarget,
            expectedTargets: Map<String, DesktopPolicyTunOutboundTarget>,
            addresses: List<String>,
            ipv6Enabled: Boolean,
        ): PolicyRouteAdmission {
            val tags = expectedTargets.keys + setOf("direct", "block")
            val route = root.optJSONObject("route")
                ?: throw IllegalArgumentException("sing-box policy TUN configuration must contain route settings.")
            require(!isWindowsHost() || !containsWindowsProcessSelector(route.optJSONArray("rules"))) {
                WINDOWS_PROCESS_SELECTOR_UNSUPPORTED
            }
            require(route.opt("auto_detect_interface") == true) {
                "sing-box policy TUN must enable auto_detect_interface to prevent routing loops."
            }
            require(route.opt("find_process") == true) { "sing-box policy TUN must enable process metadata lookup." }
            val finalOutbound = route.opt("final") as? String
                ?: throw IllegalArgumentException("sing-box policy TUN must have an explicit final outbound.")
            require(finalOutbound in tags) { "sing-box final route references an unknown outbound." }
            val usedTags = policyRouteTags(route, finalOutbound, tags)
            val usedBridge = target.isBridge ||
                expectedTargets.any { (tag, engineTarget) -> engineTarget.isBridge && tag in usedTags }
            val effectiveTags = usedTags + "engine"
            val usesWarpBridge = expectedTargets.any { (tag, engineTarget) ->
                tag in effectiveTags && engineTarget.engineId.equals("warp", true) && engineTarget.isBridge
            }
            val effectiveIpv6Enabled = ipv6Enabled && supportsIpv6(effectiveTags, expectedTargets)
            require(addresses == tunAddresses(effectiveIpv6Enabled)) {
                "sing-box TUN addresses do not match the requested IPv6 capability."
            }
            return PolicyRouteAdmission(route, usedBridge, effectiveTags, effectiveIpv6Enabled, usesWarpBridge)
        }

        private fun policyRouteTags(route: JSONObject, finalOutbound: String, tags: Set<String>): Set<String> {
            val used = mutableSetOf(finalOutbound)
            route.optJSONArray("rules")?.let { rules ->
                for (index in 0 until rules.length()) {
                    val rule = rules.optJSONObject(index)
                        ?: throw IllegalArgumentException("sing-box route rules must be objects.")
                    if (rule.has("outbound")) {
                        val outbound = rule.opt("outbound") as? String
                            ?: throw IllegalArgumentException("sing-box route rule outbound must be a string.")
                        require(outbound in tags) { "sing-box route rule references an unknown outbound." }
                        used.add(outbound)
                    }
                }
            }
            return used
        }

        private fun validateIpv4DnsGuard(dns: JSONObject) {
            val firstRule = dns.optJSONArray("rules")?.optJSONObject(0)
            val types = firstRule?.optJSONArray("query_type")
            val isPredefined = firstRule?.optString("action") == "predefined"
            val isNoError = firstRule?.optString("rcode") == "NOERROR"
            val isAaaaOnly = types?.length() == 1 && types.optString(0) == "AAAA"
            val isGuardResponse = isPredefined && isNoError
            val isGuard = firstRule?.length() == 3 && isGuardResponse && isAaaaOnly
            require(dns.optString("strategy") == "ipv4_only" && isGuard) {
                "IPv6-disabled policy DNS must suppress AAAA queries."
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

        private fun validateDnsEndpointProfiles(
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
            val validEnterpriseDns = target.enterpriseDns &&
                resolveServer.keySet() == legacyKeys + "detour" &&
                resolveServer.optString("type") == "tcp" &&
                dnsServerAddress == ENTERPRISE_DNS_ADDRESS &&
                resolveServer.policyInt("server_port") == 53 &&
                resolveServer.optString("detour") == "engine"
            val validProtectedDoh = !target.enterpriseDns && DnsProvider.entries.any {
                it.matchesSingboxServer(resolveServer)
            }
            require(
                (validEnterpriseDns || validLegacyDns || validProtectedDoh) && dns.optString("final") == realDnsTag,
            ) {
                "The policy DNS resolver configuration is invalid."
            }
            val directDns = serverObjects.singleOrNull { it.optString("tag") == DIRECT_DNS_TAG }
            val operaDefaultDns = usesOperaEngineDns(target) &&
                DnsProvider.CLOUDFLARE.matchesSingboxServer(resolveServer)
            require(!target.enterpriseDns || directDns == null && !hasDirectDns(dns)) {
                "Enterprise DNS cannot use direct resolvers."
            }
            if (directDns != null) {
                validateDirectDnsProfile(directDns, resolveServer, validLegacyDns || operaDefaultDns, legacyKeys)
            }
            require(
                serverObjects.all { it.optString("tag") in setOf(FAKEIP_DNS_TAG, realDnsTag, DIRECT_DNS_TAG) } &&
                    (serverObjects.size == 2 || directDns != null),
            ) {
                "The policy DNS server tags are invalid."
            }
            val activeBridgeInterface = target.interfaceName?.takeIf { target.isBridge }
            val protectedResolver = if (resolveServer.has("bind_interface")) {
                activeBridgeInterface != null &&
                    resolveServer.optString("bind_interface") == activeBridgeInterface &&
                    !resolveServer.has("detour")
            } else {
                !target.isBridge && resolveServer.optString("detour") == "engine"
            }
            require(protectedResolver) {
                "Real-DNS resolution must use the active protected engine, never physical direct egress."
            }
            return dnsServerAddress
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

        private fun validPolicyFakeIp(server: JSONObject): Boolean {
            val validShape = server.keySet() == setOf("type", "tag", "inet4_range", "inet6_range") &&
                server.optString("type") == "fakeip"
            val validRanges = server.optString("inet4_range") == FAKEIP_INET4_RANGE &&
                server.optString("inet6_range") == FAKEIP_INET6_RANGE
            return validShape && validRanges
        }

        private fun validatePolicyDns(
            root: JSONObject,
            target: DesktopPolicyTunOutboundTarget,
            admission: PolicyOutboundAdmission,
            routes: PolicyRouteAdmission,
            allowWindowsDirect: Boolean,
        ): PolicyDnsAdmission {
            val route = routes.route
            val usedBridge = routes.usedBridge
            val effectiveIpv6Enabled = routes.effectiveIpv6Enabled
            val expectedTargets = admission.expectedTargets
            val outbounds = admission.outbounds
            val tags = admission.tags
            val dns = requireNotNull(root.optJSONObject("dns")) {
                "sing-box policy TUN must contain DNS settings."
            }
            require(!isWindowsHost() || allowWindowsDirect || !hasDirectDns(dns)) {
                "Direct DNS is unavailable on Windows while the full-tunnel kill switch is active."
            }
            require(dns.opt("reverse_mapping") == true) {
                "The policy DNS must retain domain metadata for real DNS responses."
            }
            if (!effectiveIpv6Enabled) validateIpv4DnsGuard(dns)
            val dnsServers = requireNotNull(dns.optJSONArray("servers")) {
                "sing-box policy DNS servers must be an array."
            }
            require(dnsServers.length() in 1..3) { "The policy DNS server list is invalid." }
            val serverObjects = (0 until dnsServers.length()).map { index ->
                requireNotNull(dnsServers.optJSONObject(index)) { "The policy DNS server is invalid." }
            }
            val realDnsTag = if (usedBridge) RESOLVE_DNS_TAG else ENGINE_DNS_TAG
            require(route.opt("default_domain_resolver") == realDnsTag) {
                "The default domain resolver must use protected policy DNS."
            }
            requirePolicyDnsHijack(route.optJSONArray("rules"))
            require(serverObjects.count { it.optString("tag") == realDnsTag } == 1) {
                "The policy configuration requires a protected real-DNS resolver."
            }
            require(dnsServers.length() >= 2) { "The policy DNS server list is invalid." }
            require(serverObjects.map { it.optString("tag") }.distinct().size == serverObjects.size) {
                "The policy DNS server tags must be unique."
            }
            val fakeIp = serverObjects.singleOrNull { it.optString("tag") == FAKEIP_DNS_TAG }
            require(fakeIp != null && validPolicyFakeIp(fakeIp)) {
                "The policy FakeIP resolver is invalid."
            }
            validatePolicyResolveRules(
                route.optJSONArray("rules") ?: JSONArray(), realDnsTag,
                expectedTargets.entries.singleOrNull { it.value.engineId == "byedpi" }?.key,
            )
            SingboxPolicyDnsRules.requireQueryTypeGuards(
                requireNotNull(dns.optJSONArray("rules")) { "Policy DNS rules must be an array." },
                realDnsTag,
                if (effectiveIpv6Enabled) 0 else 1,
            )
            val dnsServerAddress = validateDnsEndpointProfiles(dns, serverObjects, target, realDnsTag)
            val requiresDirect = hasDirectRoute(route) || hasDirectRoute(outbounds) || hasDirectDns(dns)
            require(!isWindowsHost() || allowWindowsDirect || !requiresDirect) {
                "Direct routing is unavailable on Windows while the full-tunnel kill switch is active. Remove Direct rules or use a tunnel action."
            }
            validateOutboundReferences(tags)
            return PolicyDnsAdmission(dnsServerAddress, requiresDirect)
        }

        fun parse(
            sourceJson: String,
            target: DesktopPolicyTunOutboundTarget,
            availableTargets: List<DesktopPolicyTunOutboundTarget> = listOf(target),
            bypassLan: Boolean = false,
            ipv6Enabled: Boolean = true,
            allowWindowsDirect: Boolean = false,
        ): SingboxPolicyTunConfig {
            val (root, addresses) = readPolicyTun(sourceJson)
            val admission = validatePolicyOutbounds(root, target, availableTargets)
            val routeAdmission = validatePolicyRoutes(root, target, admission.expectedTargets, addresses, ipv6Enabled)
            val dnsAdmission = validatePolicyDns(root, target, admission, routeAdmission, allowWindowsDirect)
            val interfaceName = RoutePlan.SINGBOX_LINUX_INTERFACE
            val targets = admission.targets
            val bridgeTags = admission.bridgeTags
            val expectedTargets = admission.expectedTargets
            val effectiveTags = routeAdmission.effectiveTags
            val effectiveIpv6Enabled = routeAdmission.effectiveIpv6Enabled
            val usesWarpBridge = routeAdmission.usesWarpBridge
            val dnsServerAddress = dnsAdmission.dnsServerAddress
            val requiresDirect = dnsAdmission.requiresDirect
            return SingboxPolicyTunConfig(
                interfaceName = interfaceName,
                addresses = addresses,
                mtu = RoutePlan.SINGBOX_TUN_MTU,
                upstreamHosts = targets.filter { engineTarget ->
                    val targetOutboundTag = if (engineTarget.engineId ==
                        target.engineId
                    ) {
                        "engine"
                    } else {
                        targetTag(engineTarget.engineId)
                    }
                    targetOutboundTag in effectiveTags || engineTarget.policyGroupId != null
                }.flatMap(DesktopPolicyTunOutboundTarget::upstreamHosts).distinct(),
                parentLeases = PolicyParentLeases(
                    single = targets.filter { engineTarget ->
                        val targetOutboundTag = if (engineTarget.engineId == target.engineId) {
                            "engine"
                        } else {
                            targetTag(engineTarget.engineId)
                        }
                        targetOutboundTag in effectiveTags
                    }.filter {
                        it.policyGroupId == null
                    }.mapNotNull(DesktopPolicyTunOutboundTarget::parentHelperLeaseId).singleOrNull(),
                    grouped = targets.filter { it.policyGroupId != null && it.isBridge }
                        .map { checkNotNull(it.parentHelperLeaseId) },
                    byeDpi = targets.mapNotNull { it.linuxByeDpiLeaseId }.let { leases ->
                        require(leases.size <= 1) { "Only one marked ByeDPI process can own the policy egress." }
                        leases.singleOrNull()
                    },
                ),
                permittedEgressInterfaces = expectedTargets.filter { (tag, engineTarget) ->
                    engineTarget.isBridge && tag in effectiveTags
                }.values.mapNotNull(DesktopPolicyTunOutboundTarget::interfaceName),
                bridgeRouteTables = bridgeTags.indices.map { BRIDGE_TABLE_INDEX_BASE + it },
                warpTelegramRoutes = emptyList(),
                bypassLan = bypassLan,
                addressFamilies = PolicyAddressFamilies(effectiveIpv6Enabled, ipv6Enabled),
                dnsServerAddress = dnsServerAddress,
                windowsRequirements = PolicyWindowsRequirements(usesWarpBridge, requiresDirect),
                sourceJson = sourceJson,
            )
        }

        const val BRIDGE_TABLE_INDEX_BASE = RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE
        const val BRIDGE_RULE_INDEX_BASE = 18_000
    }

    /** Replaces only the validated TUN ingress with a loopback-only authenticated SOCKS ingress. */
    internal fun windowsHevSourceJson(
        port: Int,
        credentials: SocksCredentials,
        directEndpoint: WindowsDirectSocksEndpoint? = null,
    ): String {
        require(!requiresWindowsWarpHevAttachment) { WINDOWS_WARP_HEV_ATTACHMENT_UNSUPPORTED }
        require(port in 1..65_535) { "The Windows HEV SOCKS port is invalid." }
        require(!containsWindowsProcessSelector(JSONObject(sourceJson).optJSONObject("route")?.optJSONArray("rules"))) {
            WINDOWS_PROCESS_SELECTOR_UNSUPPORTED
        }
        val root = JSONObject(sourceJson)
        require(!requiresWindowsDirect || directEndpoint != null) {
            "Windows Direct requires the protected service-owned endpoint."
        }
        if (directEndpoint != null) applyWindowsDirectEndpoint(root, directEndpoint)
        val inbound = JSONObject()
            .put("type", "socks")
            .put("tag", "ozero-policy-hev")
            .put("listen", "127.0.0.1")
            .put("listen_port", port)
            .put(
                "users",
                JSONArray().put(
                    JSONObject().put("username", credentials.username).put("password", credentials.password),
                ),
            )
        root.put("inbounds", JSONArray().put(inbound))
        return root.toString()
    }
}

private fun buildRoutingConfig(
    config: RoutingConfig,
    activeTarget: DesktopPolicyTunOutboundTarget,
    availableTargets: List<DesktopPolicyTunOutboundTarget>,
    ipv6Enabled: Boolean,
    dnsServerAddress: String,
    ruleSetFiles: RoutingRuleSetFiles,
    probeHosts: List<String>,
    directDnsAddress: String,
    allowWindowsDirect: Boolean,
): String {
    require(isIpv4Literal(dnsServerAddress) && isIpv4Literal(directDnsAddress)) {
        "The policy DNS resolver must be an IPv4 address."
    }
    val targets = normalizeTargets(activeTarget, availableTargets)
    require(
        !isWindowsHost() ||
            config.enabledGroups.none { group ->
                group.sources.processNames.isNotEmpty() || group.sources.processPaths.isNotEmpty()
            },
    ) { WINDOWS_PROCESS_SELECTOR_UNSUPPORTED }
    targets.forEach(::requirePolicyTargetUpstreams)
    val tagsByEngineId = targets.associate { target ->
        target.engineId to
            if (target.engineId == activeTarget.engineId) "engine" else targetTag(target.engineId)
    }
    val engineOutbounds = targets.associate { target ->
        target.engineId to
            DesktopRoutingEngineOutbound(tagsByEngineId.getValue(target.engineId), isBridge = target.isBridge)
    }
    val actions = config.enabledGroups.map { it.action } + config.finalAction
    val usesBridge = activeTarget.isBridge ||
        actions.any { action -> action.engineId?.let(engineOutbounds::get)?.isBridge == true }
    val realDnsTag = if (usesBridge) SingboxPolicyTunConfig.RESOLVE_DNS_TAG else SingboxPolicyTunConfig.ENGINE_DNS_TAG
    val outbounds = targetOutbounds(targets, tagsByEngineId)
    val compiled = RoutingConfigSingboxCompiler.compile(
        config = config,
        activeEngine = engineOutbounds.getValue(activeTarget.engineId),
        engineOutbounds = engineOutbounds,
        files = ruleSetFiles,
        fakeipServerTag = SingboxPolicyTunConfig.FAKEIP_DNS_TAG,
        directDnsServerTag = SingboxPolicyTunConfig.DIRECT_DNS_TAG,
        resolveServerTag = realDnsTag,
        probeHosts = probeHosts,
        directAllowed = !isWindowsHost() || allowWindowsDirect,
    )
    require(!activeTarget.enterpriseDns || !compiled.usesDirectDns && config.dnsProvider == DnsProvider.ENGINE) {
        "Enterprise DNS requires the VPN resolver and cannot use direct DNS rules."
    }
    val routeRules = withNumericByeDpiResolution(compiled.routeRules, tagsByEngineId["byedpi"], realDnsTag)
    val usedTags = compiledOutboundTags(routeRules) + compiled.finalTag
    val effectiveTags = usedTags + "engine"
    val usedBridge = activeTarget.isBridge ||
        targets.any { it.isBridge && tagsByEngineId.getValue(it.engineId) in usedTags }
    // Real DNS always uses the active target, even when no route selects it.
    val effectiveIpv6Enabled = ipv6Enabled && supportsIpv6(effectiveTags, tagsByEngineId, targets)
    require(!activeTarget.isBridge || activeTarget.interfaceName != null) {
        "The active bridge must provide its protected DNS interface."
    }
    val realDns = buildRealDns(config, activeTarget, dnsServerAddress, realDnsTag, tagsByEngineId)
    val servers = JSONArray()
        .put(
            JSONObject()
                .put("type", "fakeip")
                .put("tag", SingboxPolicyTunConfig.FAKEIP_DNS_TAG)
                .put("inet4_range", SingboxPolicyTunConfig.FAKEIP_INET4_RANGE)
                .put("inet6_range", SingboxPolicyTunConfig.FAKEIP_INET6_RANGE),
        )
        .put(realDns)
    if (compiled.usesDirectDns) {
        servers.put(
            config.dnsProvider.toSingboxServer(SingboxPolicyTunConfig.DIRECT_DNS_TAG) ?: JSONObject()
                .put("type", "udp")
                .put("tag", SingboxPolicyTunConfig.DIRECT_DNS_TAG)
                .put("server", directDnsAddress)
                .put("server_port", 53),
        )
    }
    val dns = JSONObject()
        .put("servers", servers)
        .put("rules", SingboxPolicyDnsRules.withQueryTypeGuards(compiled.dnsRules, realDnsTag))
        .put("final", realDnsTag)
        // Real tunnel DNS can return addresses for domain-based policy rules too.
        .put("reverse_mapping", true)
    configureIpv4Dns(dns, effectiveIpv6Enabled)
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
    val direct = JSONObject().put("type", "direct").put("tag", "direct")
    // Dial-side lookups must use the protected default. Explicit Direct DNS is
    // selected only by DNS rules, where the question and rule order are known.
    val route = JSONObject()
        .put("find_process", true)
        .put("auto_detect_interface", true)
        .put("default_domain_resolver", realDnsTag)
        .put("final", compiled.finalTag)
        .put("rules", rules)
    if (compiled.ruleSets.length() > 0) route.put("rule_set", compiled.ruleSets)
    return JSONObject()
        .put("log", JSONObject().put("level", "warn"))
        .put("dns", dns)
        .put("inbounds", policyTunInbounds(effectiveIpv6Enabled))
        .put("outbounds", outbounds.put(direct).put(JSONObject().put("type", "block").put("tag", "block")))
        .put("route", route)
        .toString()
}

private fun buildRealDns(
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

private fun requirePolicyTargetUpstreams(target: DesktopPolicyTunOutboundTarget) {
    if (target.engineId == "byedpi") {
        require(
            !target.isBridge &&
                target.upstreamHosts.isEmpty() &&
                isMarkedStandaloneByeDpi(target.engineId, target.linuxByeDpiLeaseId)
        ) {
            "Standalone ByeDPI policy target requires its exact marked Linux process lease."
        }
    } else {
        require(target.upstreamHosts.isNotEmpty()) {
            "Each live desktop engine must declare upstream bypass endpoints."
        }
    }
}

private fun policyTunInbounds(ipv6Enabled: Boolean): JSONArray = JSONArray().put(
    JSONObject()
        .put("type", "tun")
        .put("interface_name", RoutePlan.SINGBOX_LINUX_INTERFACE)
        .put("address", JSONArray(tunAddresses(ipv6Enabled)))
        .put("mtu", RoutePlan.SINGBOX_TUN_MTU)
        .put("auto_route", false)
        .put("strict_route", true)
        .put("stack", "mixed"),
)

internal interface DesktopPolicyTunOutboundTarget {
    val engineId: String
    val upstreamHosts: List<String>
    val isBridge: Boolean
    val interfaceName: String?
    val host: String?
    val port: Int?
    val parentHelperLeaseId: String?
    val linuxByeDpiLeaseId: String? get() = null
    val policyGroupId: String? get() = null
    val supportsIpv6: Boolean get() = false
    val enterpriseDns: Boolean get() = false
    fun outboundJson(): JSONObject
}

internal data class DesktopPolicyTunBridgeTarget(
    override val engineId: String,
    override val interfaceName: String,
    override val upstreamHosts: List<String>,
    override val parentHelperLeaseId: String? = null,
    override val supportsIpv6: Boolean = engineId.lowercase() in setOf("warp", "fptn", "urnetwork"),
    override val policyGroupId: String? = null,
) : DesktopPolicyTunOutboundTarget {
    init {
        require(engineId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")))
        require(interfaceName.matches(Regex("(?i)ozero[A-Za-z0-9_.-]{0,10}")))
        require(upstreamHosts.isNotEmpty() && upstreamHosts.size <= 128)
    }
    override val isBridge: Boolean = true
    override val host: String? = null
    override val port: Int? = null
    override fun outboundJson(): JSONObject = JSONObject()
        .put("type", "bridge")
        .put("tag", "engine")
        .put("interface", interfaceName)
}

internal class DesktopPolicyTunProxyTarget(
    private val proxy: DesktopRoutingProxyTarget,
) : DesktopPolicyTunOutboundTarget {
    override val engineId: String get() = proxy.engineId
    override val upstreamHosts: List<String> get() = proxy.upstreamHosts
    override val linuxByeDpiLeaseId: String? get() = proxy.linuxByeDpiLeaseId
    override val isBridge: Boolean = false
    override val interfaceName: String? = null
    override val host: String get() = proxy.endpointHost
    override val port: Int get() = proxy.endpointPort
    override val parentHelperLeaseId: String? = null
    override val supportsIpv6: Boolean get() = engineId.lowercase() in IPV6_PROXY_ENGINES
    override fun outboundJson(): JSONObject = JSONObject(proxy.singboxOutboundJson())

    private companion object {
        val IPV6_PROXY_ENGINES = setOf("singbox", "masque", "byedpi-singbox")
    }
}

private fun compiledOutboundTags(rules: JSONArray): Set<String> = buildSet {
    for (index in 0 until rules.length()) {
        val tag = rules.getJSONObject(index).optString("outbound")
        if (tag.isNotBlank()) add(tag)
    }
}

private fun configureIpv4Dns(dns: JSONObject, ipv6Enabled: Boolean) {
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

private fun tunAddresses(ipv6Enabled: Boolean): List<String> =
    if (ipv6Enabled) RoutePlan.SINGBOX_TUN_ADDRESSES else listOf(RoutePlan.SINGBOX_TUN_ADDRESSES.first())

private fun isIpv4Literal(address: String): Boolean =
    SingboxDesktopConfigInspector.parseIpv4(address) != null

private fun supportsIpv6(
    usedTags: Set<String>,
    tagsByEngineId: Map<String, String>,
    targets: List<DesktopPolicyTunOutboundTarget>,
): Boolean = usedTags.all { tag ->
    tag in setOf("direct", "block") ||
        targets.any { target -> tagsByEngineId[target.engineId] == tag && target.supportsIpv6 }
}

private fun supportsIpv6(
    usedTags: Set<String>,
    targetsByTag: Map<String, DesktopPolicyTunOutboundTarget>,
): Boolean = usedTags.all { tag ->
    tag in setOf("direct", "block") || targetsByTag[tag]?.supportsIpv6 == true
}

private fun validateOutboundReferences(tags: Map<String, JSONObject>) {
    tags.values.forEach { outbound ->
        require(outbound.optString("type") != "direct" || !outbound.has("domain_resolver")) {
            "Direct outbound must use the protected default domain resolver."
        }
        if (outbound.has("detour")) {
            val detour = outbound.opt("detour") as? String
                ?: throw IllegalArgumentException("sing-box outbound detour must be a string.")
            require(detour in tags) { "sing-box outbound detour references an unknown outbound." }
        }
        val nested: JSONArray = outbound.optJSONArray("outbounds") ?: return@forEach
        for (index in 0 until nested.length()) {
            val tag = nested.opt(index) as? String
                ?: throw IllegalArgumentException("sing-box selector entries must be strings.")
            require(tag in tags) { "sing-box selector references an unknown outbound." }
        }
    }
}

private fun targetOutbounds(
    targets: List<DesktopPolicyTunOutboundTarget>,
    tagsByEngineId: Map<String, String>,
): JSONArray {
    val outbounds = JSONArray()
    var bridgeIndex = 0
    targets.forEach { target ->
        val outbound = target.outboundJson().put("tag", tagsByEngineId.getValue(target.engineId))
        require(outbound.optString("type") == if (target.isBridge) "bridge" else "socks") {
            "The selected engine target has an incompatible sing-box outbound type."
        }
        if (target.isBridge) {
            outbound.put("iproute2_table_index", SingboxPolicyTunConfig.BRIDGE_TABLE_INDEX_BASE + bridgeIndex)
            outbound.put("iproute2_rule_index", SingboxPolicyTunConfig.BRIDGE_RULE_INDEX_BASE + bridgeIndex * 2)
            bridgeIndex++
        }
        outbounds.put(outbound)
    }
    return outbounds
}

private fun normalizeTargets(
    activeTarget: DesktopPolicyTunOutboundTarget,
    availableTargets: List<DesktopPolicyTunOutboundTarget>,
): List<DesktopPolicyTunOutboundTarget> {
    require(availableTargets.size in 1..16) { "Policy TUN supports one to sixteen live engine targets." }
    require(availableTargets.count { it.engineId == activeTarget.engineId } == 1) {
        "The active policy engine must be included among live targets."
    }
    require(
        availableTargets.map(DesktopPolicyTunOutboundTarget::engineId).distinct().size == availableTargets.size
    ) {
        "Live policy engine identifiers must be unique."
    }
    val targets = listOf(activeTarget) + availableTargets.filterNot { it.engineId == activeTarget.engineId }
    val bridges = targets.filter(DesktopPolicyTunOutboundTarget::isBridge)
    val grouped = bridges.filter { it.policyGroupId != null }
    require(targets.none { ru.ozero.enginescore.settings.LegacyEngineMigration.isRemoved(it.engineId) }) {
        "A retired engine cannot be used as a policy target."
    }
    require(targets.none { !it.isBridge && it.policyGroupId != null }) {
        "Only native Bridge targets may carry policy group ownership."
    }
    if (grouped.isEmpty()) {
        require(bridges.count { it.parentHelperLeaseId != null } <= 1) {
            "Linux policy TUN supports one helper-owned egress target at a time."
        }
        require(!isLinuxHost() || bridges.size <= 1) {
            "Linux supports one helper-owned bridge egress target at a time."
        }
    } else {
        require(
            isLinuxHost() &&
                grouped.size == bridges.size &&
                grouped.size <= RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_COUNT &&
                grouped.map { it.policyGroupId }.distinct().size == 1 &&
                grouped.all { it.parentHelperLeaseId != null } &&
                grouped.map { it.parentHelperLeaseId }.distinct().size == grouped.size &&
                grouped.map { it.interfaceName }.distinct().size == grouped.size &&
                targets.none { !it.isBridge && it.policyGroupId == null && it.parentHelperLeaseId != null }
        ) {
            "Linux native egress targets must belong to the same bounded policy group."
        }
    }
    return targets
}

private fun targetTag(engineId: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(engineId.toByteArray(Charsets.UTF_8))
    return "ozero-engine-" + digest.take(12).joinToString("") { "%02x".format(it) }
}

private fun isWindowsHost(): Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
private fun isLinuxHost(): Boolean = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)

private fun hasDirectRoute(value: Any?, depth: Int = 0): Boolean = when {
    depth >= 32 && (value is JSONObject || value is JSONArray) -> true
    value is JSONObject -> value.keys().asSequence().any { key ->
        (key in setOf("final", "outbound", "detour") && value.opt(key) == "direct") ||
            (
                key == "outbounds" &&
                    value.optJSONArray(key)?.let { entries ->
                        (0 until entries.length()).any { entries.opt(it) == "direct" }
                    } == true
                ) ||
            hasDirectRoute(value.opt(key), depth + 1)
    }
    value is JSONArray -> (0 until value.length()).any { hasDirectRoute(value.opt(it), depth + 1) }
    else -> false
}

private fun hasDirectDns(value: Any?, depth: Int = 0): Boolean = when {
    depth >= 32 && (value is JSONObject || value is JSONArray) -> true
    value is JSONObject -> value.keys().asSequence().any { key ->
        (key == "tag" || key == "server") &&
            value.opt(key) == SingboxPolicyTunConfig.DIRECT_DNS_TAG ||
            hasDirectDns(value.opt(key), depth + 1)
    }
    value is JSONArray -> (0 until value.length()).any { hasDirectDns(value.opt(it), depth + 1) }
    else -> false
}

private fun usesDirect(policy: DesktopRoutingPolicy): Boolean =
    policy.defaultAction == DesktopRoutingAction.DIRECT ||
        policy.rules.any { it.enabled && it.action == DesktopRoutingAction.DIRECT }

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

private fun validatePolicyResolveRules(rules: JSONArray, realDnsTag: String, byeDpiTag: String?) {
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
                require(globallyResolved || !policyRuleNeedsIpResolution(rule)) {
                    "IP policy routes require protected DNS resolution."
                }
                if (byeDpiTag != null && rule.optString("outbound") == byeDpiTag && !globallyResolved) {
                    require(isMatchingByeDpiResolve(rules.optJSONObject(index - 1), rule, realDnsTag, byeDpiTag)) {
                        "Marked ByeDPI requires numeric destination resolution before its route."
                    }
                }
                seenRoute = true
            }
            else -> throw IllegalArgumentException("Policy route action is invalid.")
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

private fun requirePolicyDnsHijack(rules: JSONArray?) {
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

internal const val ENTERPRISE_DNS_ADDRESS = "203.0.113.53"

private fun enterpriseDns(tag: String): JSONObject = JSONObject()
    .put("type", "tcp")
    .put("tag", tag)
    .put("server", ENTERPRISE_DNS_ADDRESS)
    .put("server_port", 53)
    .put("detour", "engine")
