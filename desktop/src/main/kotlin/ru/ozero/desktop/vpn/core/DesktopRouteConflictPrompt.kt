package ru.ozero.desktop.vpn.core

import ru.ozero.desktop.DesktopVpnRouteOwner
import ru.ozero.desktop.settings.DesktopStrings

internal enum class DesktopVpnHandoverManager(val wireValue: String, val displayName: String) {
    NETWORK_MANAGER("network-manager", "NetworkManager"),
    SYSTEMD_OPENVPN("systemd-openvpn", "systemd/OpenVPN"),
    SYSTEMD_WG_QUICK("systemd-wg-quick", "systemd/wg-quick"),
    SYSTEMD_AWG_QUICK("systemd-awg-quick", "systemd/awg-quick"),
    KARING("karing", "Karing"),
    MANUAL("manual", "VPN");

    companion object {
        fun fromWireValue(value: String): DesktopVpnHandoverManager? = entries.firstOrNull { it.wireValue == value }
    }
}

internal data class DesktopRouteConflictPrompt(
    val engineId: String,
    val interfaceName: String,
    val ownerName: String?,
    val handoverManager: DesktopVpnHandoverManager,
    val observedRoute: DesktopVpnRouteOwner? = null,
    val observedRouteCount: Int = 0,
    val adapterDescription: String? = null,
    /** Null for a manual start. Auto resumes at the conflicting engine, even when it is the last one. */
    val remainingAutoPriority: List<String>? = null,
) {
    val canAutomaticallyHandover: Boolean
        get() {
            if (handoverManager == DesktopVpnHandoverManager.MANUAL) return false
            val supported = if (handoverManager == DesktopVpnHandoverManager.KARING) {
                isKaringOwner(ownerName) && desktopKaringHandoverSupported(engineId)
            } else {
                desktopIdentityBoundHandoverSupported(engineId)
            }
            val route = observedRoute ?: return false
            val sameRoute = route.interfaceName == interfaceName && (route.interfaceIndex ?: 0) > 0
            val routeCountAllowed = observedRouteCount <= 1 || handoverManager == DesktopVpnHandoverManager.KARING
            return supported && sameRoute && routeCountAllowed
        }
}

private fun desktopKaringHandoverSupported(engineId: String): Boolean {
    val os = System.getProperty("os.name").orEmpty()
    return (os.startsWith("Linux", ignoreCase = true) || os.startsWith("Windows", ignoreCase = true)) &&
        engineId.uppercase() in setOf("WARP", "FPTN", "URNETWORK", "SINGBOX", "BYEDPI", "OPERA", "MASQUE", "GFVPN")
}

internal fun desktopIdentityBoundHandoverSupported(engineId: String): Boolean = when {
    System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> true
    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ->
        engineId.uppercase() in setOf("SINGBOX", "GFVPN", "WARP", "OPERA", "MASQUE")
    else -> false
}

internal fun desktopRouteConflictPrompt(
    engineId: String,
    outcome: DesktopEngineStartOutcome.Failed,
): DesktopRouteConflictPrompt? {
    if (outcome.errorCode != "ROUTE_CONFLICT") return null
    val interfaceName = outcome.conflictInterface ?: return null
    val manager = DesktopVpnHandoverManager.fromWireValue(outcome.handoverManager.orEmpty())
        ?: DesktopVpnHandoverManager.KARING.takeIf { isKaringOwner(outcome.conflictOwner) }
        ?: DesktopVpnHandoverManager.MANUAL
    return DesktopRouteConflictPrompt(
        engineId, interfaceName, outcome.conflictOwner, manager,
        adapterDescription = outcome.conflictAdapterDescription,
    )
}

internal fun desktopRouteConflictTitle(
    prompt: DesktopRouteConflictPrompt,
    language: String = "ru",
): String = buildString {
    append(DesktopStrings.get("dialog_handover_title", language, prompt.interfaceName))
    prompt.ownerName?.let { append(' ').append(DesktopStrings.get("dialog_handover_owner", language, it)) }
    prompt.adapterDescription?.let { append(' ').append(DesktopStrings.get("dialog_handover_driver", language, it)) }
    if (prompt.adapterDescription != null && prompt.ownerName == null) {
        append(' ').append(DesktopStrings.get("dialog_handover_owner_unknown", language))
    }
}

internal fun desktopRouteConflictInstructions(
    prompt: DesktopRouteConflictPrompt,
    canAutomaticallyHandover: Boolean = prompt.canAutomaticallyHandover,
    language: String = "ru",
): String {
    if (!canAutomaticallyHandover) {
        val manager = prompt.handoverManager.displayName
        val reason = if (prompt.canAutomaticallyHandover) {
            DesktopStrings.get("dialog_handover_policy_reason", language)
        } else {
            DesktopStrings.get("dialog_handover_unconfirmed_reason", language)
        }
        return DesktopStrings.get("dialog_handover_manual", language, manager, reason)
    }
    if (prompt.handoverManager == DesktopVpnHandoverManager.KARING) {
        return DesktopStrings.get("dialog_handover_karing", language)
    }
    val manager = prompt.handoverManager.displayName
    return DesktopStrings.get("dialog_handover_automatic", language, manager)
}
