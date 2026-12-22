package ru.ozero.desktop.vpn.routing

import ru.ozero.shared.routing.requireSupportedRoutingAction
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

/** Reads older desktop policies and delegates the current format to the shared codec. */
object DesktopRoutingConfigJson {
    const val SCHEMA_VERSION = RoutingConfigCodec.SCHEMA_VERSION
    private const val N21_PLACEHOLDER = "ozero-new-rule.exe"

    fun fromJson(json: String): RoutingConfig {
        require(json.toByteArray(Charsets.UTF_8).size <= DesktopRoutingPolicyJson.MAX_JSON_BYTES) {
            "Routing policy JSON exceeds the size limit"
        }
        val version = try {
            org.json.JSONObject(json).opt("version") as? Int
        } catch (_: org.json.JSONException) {
            throw IllegalArgumentException("Routing policy JSON is invalid")
        }
        return when (version) {
            1, 2 -> fromLegacy(DesktopRoutingPolicyJson.fromJson(json))
            SCHEMA_VERSION -> RoutingConfigCodec.fromJson(json)
            else -> throw IllegalArgumentException("Routing policy version is unsupported")
        }
    }

    fun toJson(config: RoutingConfig): String = RoutingConfigCodec.toJson(config)
    fun validateGroup(group: RoutingGroup) = RoutingConfigCodec.validateGroup(group)
    fun canonicalDomain(value: String): String? = RoutingConfigCodec.canonicalDomain(value)
    fun canonicalCidr(value: String): String? = RoutingConfigCodec.canonicalCidr(value)

    /** Migration v2 → v3: one group per rule in priority order, AND semantics and actions preserved. */
    fun fromLegacy(policy: DesktopRoutingPolicy): RoutingConfig = RoutingConfig(
        groups = policy.rules.withIndex()
            .sortedWith(compareByDescending<IndexedValue<DesktopRoutingRule>> { it.value.priority }.thenBy { it.index })
            .map { (_, rule) ->
                // N-21: the old editor inserted a disabled placeholder rule with a fake process name.
                val placeholder = !rule.enabled &&
                    rule.processNames == listOf(N21_PLACEHOLDER) &&
                    rule.processPaths.isEmpty() &&
                    rule.domains.isEmpty() &&
                    rule.domainSuffixes.isEmpty() &&
                    rule.ipCidrs.isEmpty()
                RoutingGroup(
                    id = rule.id,
                    name = rule.id,
                    enabled = rule.enabled,
                    action = legacyAction(rule.action, rule.engineId),
                    sources = RoutingGroupSources(
                        domains = rule.domains,
                        domainSuffixes = rule.domainSuffixes,
                        ipCidrs = rule.ipCidrs,
                        processNames = if (placeholder) emptyList() else rule.processNames,
                        processPaths = rule.processPaths,
                    ),
                    matchAll = rule.matchMode == DesktopRoutingMatchMode.ALL,
                )
            },
        finalAction = legacyAction(policy.defaultAction, policy.defaultEngineId),
        // v2 had no private-network rule; keep migrated behaviour identical.
        privateDirect = false,
    )

    private fun legacyAction(action: DesktopRoutingAction, engineId: String?): RoutingGroupAction = when (action) {
        DesktopRoutingAction.ENGINE -> engineId?.let(RoutingGroupAction::engine) ?: RoutingGroupAction.Auto
        DesktopRoutingAction.DIRECT -> RoutingGroupAction.Direct
        DesktopRoutingAction.BLOCK -> RoutingGroupAction.Block
    }.also(::requireSupportedRoutingAction)
}
