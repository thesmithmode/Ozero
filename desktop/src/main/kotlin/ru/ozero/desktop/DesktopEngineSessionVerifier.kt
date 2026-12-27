package ru.ozero.desktop

internal object DesktopEngineSessionVerifier {
    fun policyEngineIdForAttempt(
        attemptedEngineId: String,
        singboxUsesByeDpiChain: Boolean = false,
        standaloneByeDpiPolicySupported: Boolean = false,
    ): String? = when (attemptedEngineId.uppercase()) {
        "BYEDPI" -> when {
            standaloneByeDpiPolicySupported -> "byedpi"
            else -> null
        }
        "WARP" -> "warp"
        "FPTN" -> "fptn"
        "URNETWORK" -> "urnetwork"
        "SINGBOX" -> if (singboxUsesByeDpiChain) "byedpi-singbox" else "singbox"
        "OPERA" -> "opera"
        "MASQUE" -> "masque"
        "GFVPN" -> GFVPN_ENGINE_ID
        else -> null
    }

    // This identifies a component for cleanup and duplicate accounting, not the selected owner.
    fun isPolicyByeDpiEngine(engineId: String?): Boolean =
        engineId == "byedpi" || engineId == "byedpi-singbox"

    fun ownsCurrentSession(
        attemptedEngineId: String,
        activePolicyEngineId: String?,
        expectedPolicyEngineId: String?,
    ): Boolean = when {
        expectedPolicyEngineId.equals("byedpi-singbox", ignoreCase = true) &&
            !attemptedEngineId.equals("SINGBOX", ignoreCase = true) -> false
        expectedPolicyEngineId != null -> activePolicyEngineId.equals(expectedPolicyEngineId, ignoreCase = true)
        attemptedEngineId.equals("WARP", ignoreCase = true) -> activePolicyEngineId == null
        attemptedEngineId.equals("BYEDPI", ignoreCase = true) -> activePolicyEngineId == null
        else -> false
    }

    suspend fun disconnectIfCurrentOwner(
        attemptedEngineId: String,
        activePolicyEngineId: String?,
        expectedPolicyEngineId: String?,
        disconnect: suspend () -> Boolean,
    ): Boolean = if (ownsCurrentSession(attemptedEngineId, activePolicyEngineId, expectedPolicyEngineId)) {
        disconnect()
    } else {
        true
    }

    fun markVerified(
        attemptedEngineId: String,
        activePolicyEngineId: String?,
        expectedPolicyEngineId: String?,
        markPolicyRuntime: () -> Boolean,
        markWarp: () -> Boolean,
        markFptn: () -> Boolean,
        markByeDpi: () -> Boolean,
        markUrNetwork: () -> Boolean,
    ): Boolean {
        if (!ownsCurrentSession(attemptedEngineId, activePolicyEngineId, expectedPolicyEngineId)) return false
        val policyVerified = if (expectedPolicyEngineId == null) {
            attemptedEngineId.equals("BYEDPI", ignoreCase = true) && markByeDpi()
        } else {
            markPolicyRuntime()
        }
        if (!policyVerified) return false
        return when (attemptedEngineId.uppercase()) {
            "WARP" -> markWarp()
            "FPTN" -> markFptn()
            "URNETWORK" -> markUrNetwork()
            else -> true
        }
    }
}
