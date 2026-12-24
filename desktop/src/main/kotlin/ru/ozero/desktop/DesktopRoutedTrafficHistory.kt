package ru.ozero.desktop

import java.util.Locale
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal fun policyTrafficHistoryEngineId(engineId: String?): String {
    val normalized = engineId?.lowercase(Locale.ROOT) ?: return "PROXY"
    return if (normalized == "byedpi-singbox") "BYEDPI" else normalized.uppercase(Locale.ROOT)
}

internal data class PolicyTrafficHistoryDecision(
    val engineId: String?,
    val phase: DesktopTrafficSessionPhase,
)

internal class PolicyTrafficHistoryGate {
    private var verifiedEngineId: String? = null

    @Synchronized
    fun observe(
        engineId: String?,
        state: DesktopVpnController.State,
        routedEngineVerified: Boolean,
    ): PolicyTrafficHistoryDecision {
        val phase = state.verifiedTrafficHistoryPhase()
        if (phase == DesktopTrafficSessionPhase.STOPPING ||
            phase == DesktopTrafficSessionPhase.STOPPED ||
            phase == DesktopTrafficSessionPhase.FAILED
        ) {
            verifiedEngineId = null
            return PolicyTrafficHistoryDecision(engineId, phase)
        }

        val normalizedEngineId = engineId?.lowercase(Locale.ROOT)
        if (normalizedEngineId != null && verifiedEngineId != null && normalizedEngineId != verifiedEngineId) {
            verifiedEngineId = null
        }
        verifiedEngineId?.let { return PolicyTrafficHistoryDecision(it, DesktopTrafficSessionPhase.ACTIVE) }
        if (phase == DesktopTrafficSessionPhase.ACTIVE && routedEngineVerified && normalizedEngineId != null) {
            verifiedEngineId = normalizedEngineId
            return PolicyTrafficHistoryDecision(normalizedEngineId, DesktopTrafficSessionPhase.ACTIVE)
        }
        val pendingPhase = if (phase == DesktopTrafficSessionPhase.ACTIVE) {
            DesktopTrafficSessionPhase.STARTING
        } else {
            phase
        }
        return PolicyTrafficHistoryDecision(normalizedEngineId, pendingPhase)
    }
}

internal fun routedPolicyEngineIsVerified(
    engineId: String?,
    fptnVerified: Boolean,
    urNetworkVerified: Boolean,
): Boolean = when (engineId?.lowercase(Locale.ROOT)) {
    "fptn" -> fptnVerified
    "urnetwork" -> urNetworkVerified
    else -> true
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
): DesktopTrafficSessionPhase = if (
    DesktopEngineSessionVerifier.isPolicyByeDpiEngine(activePolicyEngineId?.lowercase(Locale.ROOT))
) {
    DesktopTrafficSessionPhase.STOPPED
} else {
    standalonePhase
}
