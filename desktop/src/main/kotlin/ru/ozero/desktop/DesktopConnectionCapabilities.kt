package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.vpn.routing.WindowsRouteSafety
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction

private const val WINDOWS_POLICY_WARP_UNSUPPORTED =
    "Windows не поддерживает WARP внутри пользовательских правил маршрутизации. Уберите WARP из правил " +
        "или выберите отдельный полный туннель WARP."

internal fun isWindowsStandaloneWarpConfig(config: RoutingConfig): Boolean =
    config.enabledGroups.isEmpty() &&
        config.finalAction == RoutingGroupAction.Auto &&
        config.dnsProvider == DnsProvider.ENGINE

internal fun DesktopAppState.isWindowsStandaloneWarpAttempt(engineId: String): Boolean =
    System.getProperty("os.name").startsWith("Windows", ignoreCase = true) &&
        engineId == DesktopEngineOption.WARP.name &&
        isWindowsStandaloneWarpConfig(routingEditor.config)

internal fun DesktopAppState.windowsWarpRoutingFailure(
    engineId: String,
    slot: DesktopWarpProfileSlot?,
): String? {
    if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return null
    if (!isWindowsStandaloneWarpAttempt(engineId)) {
        return WINDOWS_POLICY_WARP_UNSUPPORTED.takeIf { "warp" in requiredPolicyEngineIds(engineId.lowercase()) }
    }
    val config = slot?.profile?.config ?: return null // First connect may still register a profile.
    val bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN
    if (WindowsRouteSafety.supportsStandaloneWarp(config, userPreferences.ipv6Enabled, bypassLan)) return null
    return "Для WARP в Windows нужны адрес туннеля и полное покрытие AllowedIPs для каждой версии IP в маршрутах. " +
        "Для обхода локальной сети нужен полный маршрут IPv4."
}

internal fun DesktopAppState.invalidWindowsLanBypass(): Boolean =
    System.getProperty("os.name").startsWith("Windows", ignoreCase = true) &&
        userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN &&
        !routingEditor.config.privateDirect

internal fun desktopIdentityBoundPolicySupported(linux: Boolean, required: Set<String>): Boolean =
    !linux || required.none { it in setOf("fptn", "urnetwork", "byedpi", "byedpi-singbox", "tgwss") }

internal fun DesktopAppState.identityBoundPolicySupported(engineId: String): Boolean {
    val linux = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
    val policyEngineId = desktopPolicyEngineIdForAttempt(engineId) ?: engineId.lowercase()
    return desktopIdentityBoundPolicySupported(linux, requiredPolicyEngineIds(policyEngineId))
}

internal fun DesktopAppState.requiresManualPolicyHandover(engineId: String, route: DesktopVpnRouteOwner?): Boolean =
    route != null && route.handoverManager != "karing" && !identityBoundPolicySupported(engineId)
