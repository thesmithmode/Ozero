package ru.ozero.desktop

internal object DesktopEngineSessionVerifier {
    fun ownsCurrentSession(attemptedEngineId: String, activePolicyEngineId: String?): Boolean {
        val activePolicy = activePolicyEngineId?.lowercase()
        return when (attemptedEngineId.uppercase()) {
            "BYEDPI" -> activePolicy == null || activePolicy == "byedpi-singbox"
            "WARP" -> activePolicy == "warp"
            "FPTN" -> activePolicy == "fptn"
            "URNETWORK" -> activePolicy == "urnetwork"
            "SINGBOX" -> activePolicy == "singbox"
            "OPERA" -> activePolicy == "opera"
            "MASTERDNS" -> activePolicy == "masterdns"
            "MASQUE" -> activePolicy == "masque"
            else -> false
        }
    }

    suspend fun disconnectIfCurrentOwner(
        attemptedEngineId: String,
        activePolicyEngineId: String?,
        disconnect: suspend () -> Boolean,
    ): Boolean = if (ownsCurrentSession(attemptedEngineId, activePolicyEngineId)) disconnect() else true

    fun markVerified(
        attemptedEngineId: String,
        activePolicyEngineId: String?,
        markPolicyRuntime: () -> Boolean,
        markWarp: () -> Boolean,
        markFptn: () -> Boolean,
        markByeDpi: () -> Boolean,
        markUrNetwork: () -> Boolean,
    ): Boolean {
        val activePolicy = activePolicyEngineId?.lowercase()
        return when (attemptedEngineId.uppercase()) {
            "WARP" -> activePolicy == "warp" && markPolicyRuntime() && markWarp()
            "FPTN" -> activePolicy == "fptn" && markPolicyRuntime() && markFptn()
            "URNETWORK" -> activePolicy == "urnetwork" && markPolicyRuntime() && markUrNetwork()
            "BYEDPI" -> when (activePolicy) {
                "byedpi-singbox" -> markPolicyRuntime()
                null -> markByeDpi()
                else -> false
            }
            "SINGBOX" -> activePolicy == "singbox" && markPolicyRuntime()
            "OPERA" -> activePolicy == "opera" && markPolicyRuntime()
            "MASTERDNS" -> activePolicy == "masterdns" && markPolicyRuntime()
            "MASQUE" -> activePolicy == "masque" && markPolicyRuntime()
            else -> false
        }
    }
}
