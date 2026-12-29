package ru.ozero.desktop

import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopArguments
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction

internal const val LAN_BYPASS_CONFLICT = "Обход локальной сети несовместим с запретом прямого доступа к ней."

private fun invalidLanBypass(config: RoutingConfig, bypassLan: Boolean): Boolean =
    bypassLan && !config.privateDirect

internal fun invalidLinuxPolicyLanBypass(config: RoutingConfig, bypassLan: Boolean): Boolean =
    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) && invalidLanBypass(config, bypassLan)

/** The legacy HEV fast path cannot apply custom routing or DNS. */
internal fun requiresStandaloneByeDpiPolicy(config: RoutingConfig): Boolean =
    config.enabledGroups.isNotEmpty() ||
        config.finalAction != RoutingGroupAction.Auto ||
        config.dnsProvider != DnsProvider.ENGINE

internal fun DesktopAppState.usesLinuxStandaloneByeDpiPolicy(): Boolean =
    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
        byeDpiCapabilities.availableForFullTunnel &&
        preferStandaloneByeDpiPolicy(routingEditor.config, runCatching { byeDpiSettings.effectiveArgs() }.getOrNull())

internal fun standaloneByeDpiPolicyFailure(
    config: RoutingConfig,
    bypassLan: Boolean,
    customDns: Boolean = false,
): String? = when {
    customDns || requiresStandaloneByeDpiPolicy(config) ->
        "Полный туннель ByeDPI требует DNS движка и изменения правил. " +
            "Чтобы сохранить правила, включите цепочку с профилем sing-box."
    invalidLanBypass(config, bypassLan) -> LAN_BYPASS_CONFLICT
    else -> null
}

internal fun markedByeDpiPolicySetupFailure(config: RoutingConfig, bypassLan: Boolean, args: String): String? {
    if (invalidLanBypass(config, bypassLan)) return LAN_BYPASS_CONFLICT
    val options = ByeDpiDesktopArguments.parse(args) ?: return BYEDPI_CONFIG
    if (config.dnsProvider == DnsProvider.ENGINE && ("-U" in options || "--no-udp" in options)) {
        return "ByeDPI отключает UDP. Выберите защищённый DNS-over-HTTPS или разрешите UDP в параметрах ByeDPI."
    }
    return null
}

internal fun DesktopAppState.desktopRoutingSetupFailure(
    engineId: String,
    warpSlot: DesktopWarpProfileSlot? = selectedWarpProfile,
): String? {
    if (!routingEditor.valid) return "Исправьте ошибки правил маршрутизации перед подключением."
    if (invalidWindowsLanBypass() ||
        invalidLinuxPolicyLanBypass(
            routingEditor.config, userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
        )
    ) {
        return LAN_BYPASS_CONFLICT
    }
    val primary = desktopPolicyEngineIdForAttempt(engineId) ?: engineId.lowercase()
    if (primary == "tgwss" || "tgwss" in requiredPolicyEngineIds(primary)) {
        return DesktopStrings.get("desktop_removed_engine", DesktopStrings.resolveTag(userPreferences.languageTag))
    }
    val byeDpiFailure = if (engineId != DesktopEngineOption.BYEDPI.name) {
        null
    } else if (usesLinuxStandaloneByeDpiPolicy()) {
        markedByeDpiPolicySetupFailure(
            routingEditor.config,
            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
            runCatching { byeDpiSettings.effectiveArgs() }.getOrNull() ?: return BYEDPI_CONFIG,
        )
    } else {
        standaloneByeDpiPolicyFailure(
            routingEditor.config,
            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
            customDns = byeDpiSettings.dnsServers.isNotEmpty(),
        )
    }
    return byeDpiFailure ?: windowsWarpRoutingFailure(engineId, warpSlot)
}
