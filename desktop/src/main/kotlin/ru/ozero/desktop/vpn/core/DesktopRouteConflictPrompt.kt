package ru.ozero.desktop.vpn.core

internal enum class DesktopVpnHandoverManager(val wireValue: String, val displayName: String) {
    NETWORK_MANAGER("network-manager", "NetworkManager"),
    SYSTEMD_OPENVPN("systemd-openvpn", "systemd/OpenVPN"),
    SYSTEMD_WG_QUICK("systemd-wg-quick", "systemd/wg-quick");

    companion object {
        fun fromWireValue(value: String): DesktopVpnHandoverManager? = entries.firstOrNull { it.wireValue == value }
    }
}

internal data class DesktopRouteConflictPrompt(
    val engineId: String,
    val interfaceName: String,
    val ownerName: String?,
    val handoverManager: DesktopVpnHandoverManager,
)

internal fun desktopRouteConflictPrompt(
    engineId: String,
    outcome: DesktopEngineStartOutcome.Failed,
): DesktopRouteConflictPrompt? {
    if (outcome.errorCode != "ROUTE_CONFLICT") return null
    val interfaceName = outcome.conflictInterface ?: return null
    val manager = DesktopVpnHandoverManager.fromWireValue(outcome.handoverManager ?: return null) ?: return null
    return DesktopRouteConflictPrompt(engineId, interfaceName, outcome.conflictOwner, manager)
}

internal fun desktopRouteConflictTitle(prompt: DesktopRouteConflictPrompt): String = buildString {
    append("Обнаружен активный VPN через интерфейс ")
    append(prompt.interfaceName)
    prompt.ownerName?.let { append(" (владелец: ").append(it).append(')') }
}

internal fun desktopRouteConflictInstructions(prompt: DesktopRouteConflictPrompt): String {
    val manager = prompt.handoverManager.displayName
    return "Подтверждённый VPN под управлением $manager. Ozero может временно переключить его " +
        "после вашего согласия. Иначе отключите его в приложении или $manager."
}
