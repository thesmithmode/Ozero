package ru.ozero.desktop

import java.util.Locale
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal fun policyTrafficHistoryEngineId(engineId: String?): String {
    val normalized = engineId?.lowercase(Locale.ROOT) ?: return "PROXY"
    return if (normalized == "byedpi-singbox") "BYEDPI" else normalized.uppercase(Locale.ROOT)
}

internal fun DesktopVpnController.State.verifiedTrafficHistoryPhase(): DesktopTrafficSessionPhase = when (this) {
    DesktopVpnController.State.VERIFIED -> DesktopTrafficSessionPhase.ACTIVE
    DesktopVpnController.State.STOPPING -> DesktopTrafficSessionPhase.STOPPING
    DesktopVpnController.State.STOPPED -> DesktopTrafficSessionPhase.STOPPED
    DesktopVpnController.State.FAILED -> DesktopTrafficSessionPhase.FAILED
    DesktopVpnController.State.STARTING,
    DesktopVpnController.State.ACTIVE_UNVERIFIED -> DesktopTrafficSessionPhase.STARTING
}

internal fun standaloneByeDpiTrafficHistoryPhase(
    activePolicyEngineId: String?,
    standalonePhase: DesktopTrafficSessionPhase,
): DesktopTrafficSessionPhase = if (activePolicyEngineId.equals("byedpi-singbox", ignoreCase = true)) {
    DesktopTrafficSessionPhase.STOPPED
} else {
    standalonePhase
}
