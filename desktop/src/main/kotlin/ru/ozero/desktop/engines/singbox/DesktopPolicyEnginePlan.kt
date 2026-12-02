package ru.ozero.desktop.engines.singbox

import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

internal data class DesktopProxyTargetAvailability(
    val singbox: Boolean = false,
    val byeDpiSingbox: Boolean = false,
    val opera: Boolean = false,
    val masque: Boolean = false,
    val masterDns: Boolean = false,
)

internal object DesktopPolicyEnginePlan {
    fun requiredTargetIds(activeEngineId: String, policy: DesktopRoutingPolicy): Set<String> = buildSet {
        add(activeEngineId)
        if (policy.defaultAction == DesktopRoutingAction.ENGINE) {
            policy.defaultEngineId?.let(::add)
        }
        policy.rules.asSequence()
            .filter { it.enabled && it.action == DesktopRoutingAction.ENGINE }
            .mapNotNullTo(this) { it.engineId }
    }

    fun configuredProxyTargetIds(availability: DesktopProxyTargetAvailability): List<String> = buildList {
        if (availability.singbox) add("singbox")
        if (availability.byeDpiSingbox) add("byedpi-singbox")
        if (availability.opera) add("opera")
        if (availability.masque) add("masque")
        if (availability.masterDns) add("masterdns")
    }

    fun additionalTargetIds(
        required: Set<String>,
        alreadyPrepared: Set<String>,
        configured: List<String>,
    ): List<String> {
        require(
            !("singbox" in required && "byedpi-singbox" in required) &&
                !("singbox" in required && "byedpi-singbox" in alreadyPrepared) &&
                !("byedpi-singbox" in required && "singbox" in alreadyPrepared)
        ) {
            "The standalone Sing-box profile and ByeDPI → Sing-box chain share a fixed local SOCKS port " +
                "and cannot run together."
        }
        val needed = required - alreadyPrepared
        val missing = needed - configured.toSet()
        require(missing.isEmpty()) {
            "Routing policy references unavailable live targets: ${missing.sorted().joinToString()}. " +
                "Only configured SOCKS engines can be started alongside the selected Bridge target."
        }
        return configured.filter { it in needed }
    }
}
