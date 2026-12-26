package ru.ozero.desktop.engines.singbox

import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.shared.routing.RoutingRulePreview
import ru.ozero.shared.routing.RoutingRulePreviewResult
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingRegionSelection

internal const val REGION_PROBE_BLOCK = "health-region-direct"
internal const val REGION_PROBE_HOST = "ipapi.co"

/** Project the effective groups onto the fixed public HTTPS endpoints, not onto arbitrary user traffic. */
internal fun publicHealthProbePolicy(
    routing: RoutingConfig,
    engineId: String,
    requireProtectedDns: Boolean = false,
): DesktopRoutingPolicy {
    val denied = PROBE_HOSTS.filterNot { routing.permitsPublicHealthProbe(it, engineId, requireProtectedDns) }
    val exclusions = if (denied.isEmpty()) {
        emptyList()
    } else {
        listOf(
            DesktopRoutingRule(
                if (routing.regionBlocksProbe(engineId, denied, requireProtectedDns)) {
                    REGION_PROBE_BLOCK
                } else {
                    "health-exclusions"
                },
                0, true, domains = denied, action = DesktopRoutingAction.BLOCK,
            ),
        )
    }
    return DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, exclusions)
}

private fun RoutingConfig.regionBlocksProbe(
    engineId: String,
    denied: List<String>,
    requireProtectedDns: Boolean,
): Boolean {
    if (denied.size != PROBE_HOSTS.size || REGION_PROBE_HOST !in denied) return false
    val region = RoutingRegionSelection.selectedCountry(this) ?: return false
    val regionId = RoutingRegionSelection.GROUP_ID_PREFIX + region
    val group = groups.singleOrNull { it.id == regionId } ?: return false
    if (group.action.kind != RoutingGroupActionKind.DIRECT) return false
    return copy(groups = groups.filterNot { it.id == regionId })
        .permitsPublicHealthProbe(REGION_PROBE_HOST, engineId, requireProtectedDns)
}

private fun RoutingConfig.permitsPublicHealthProbe(
    host: String,
    engineId: String,
    requireProtectedDns: Boolean,
): Boolean {
    // Each user group precedes the compiler's public-health override. For an unresolvable
    // process/IP/SRS selector both match and fall-through are possible: neither may escape.
    for (group in enabledGroups) {
        val matching = RoutingRulePreview.check(copy(groups = listOf(group), privateDirect = false), host)
        val throughActive = group.action.usesEngine(engineId)
        val protectedDns = !requireProtectedDns || group.effectiveDnsMode != RoutingDnsMode.DIRECT
        when (matching) {
            is RoutingRulePreviewResult.Match -> return throughActive && protectedDns
            is RoutingRulePreviewResult.Uncertain -> if (!throughActive || !protectedDns) return false
            is RoutingRulePreviewResult.Default -> Unit
            RoutingRulePreviewResult.InvalidDomain -> return false
        }
    }
    // The compiler may override final Direct for health probes; Windows reports it unverified
    // unless the user explicitly selected the active engine for the probe.
    return finalAction.usesEngine(engineId) ||
        (!requireProtectedDns && finalAction.kind == RoutingGroupActionKind.DIRECT)
}

private fun RoutingGroupAction.usesEngine(active: String): Boolean = when (kind) {
    RoutingGroupActionKind.AUTO -> true
    RoutingGroupActionKind.ENGINE -> engineId == active
    RoutingGroupActionKind.DIRECT, RoutingGroupActionKind.BLOCK -> false
}
