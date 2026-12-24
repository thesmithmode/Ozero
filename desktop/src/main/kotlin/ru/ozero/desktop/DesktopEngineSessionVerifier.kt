package ru.ozero.desktop

internal object DesktopEngineSessionVerifier {
    fun policyEngineIdForAttempt(
        attemptedEngineId: String,
        singboxUsesByeDpiChain: Boolean = false,
        byeDpiUsesSingboxChain: Boolean = false,
        telegramWssPolicySupported: Boolean = false,
    ): String? = when (attemptedEngineId.uppercase()) {
        "BYEDPI" -> if (byeDpiUsesSingboxChain) "byedpi-singbox" else null
        "TGWSS" -> "tgwss".takeIf { telegramWssPolicySupported }
        "WARP" -> "warp"
        "FPTN" -> "fptn"
        "URNETWORK" -> "urnetwork"
        "SINGBOX" -> if (singboxUsesByeDpiChain) "byedpi-singbox" else "singbox"
        "OPERA" -> "opera"
        "MASQUE" -> "masque"
        "GFVPN" -> GFVPN_ENGINE_ID
        else -> null
    }

    fun ownsCurrentSession(
        attemptedEngineId: String,
        activePolicyEngineId: String?,
        expectedPolicyEngineId: String?,
    ): Boolean = when {
        expectedPolicyEngineId != null -> activePolicyEngineId.equals(expectedPolicyEngineId, ignoreCase = true)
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
