package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopUserPreferences

/** Input captured when the user requests a connection, before waiting for another owner. */
internal data class OperaAttemptInputs(
    val region: String,
    val selection: String,
    val serverAddress: String?,
    val ipv6Enabled: Boolean,
    val bypassLan: Boolean,
    val manualEngineId: String?,
) {
    override fun toString(): String = "OperaAttemptInputs(<redacted>)"
}

internal fun DesktopUserPreferences.operaAttemptInputs(): OperaAttemptInputs = OperaAttemptInputs(
    region = operaRegion,
    selection = operaSelection,
    serverAddress = operaServerAddress,
    ipv6Enabled = ipv6Enabled,
    bypassLan = splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
    manualEngineId = manualEngineId,
)

internal data class OperaAttemptGuard(val inputs: OperaAttemptInputs, val generation: Long)

internal fun DesktopAppState.captureOperaAttempt(): OperaAttemptGuard = synchronized(operaAttemptLock) {
    OperaAttemptGuard(userPreferences.operaAttemptInputs(), operaAttemptGeneration.get())
}

internal fun DesktopAppState.operaAttemptChanged(guard: OperaAttemptGuard): Boolean = synchronized(operaAttemptLock) {
    guard.generation != operaAttemptGeneration.get() || guard.inputs != userPreferences.operaAttemptInputs()
}

internal fun DesktopAppState.saveOperaSettings(region: String, selection: String, address: String?): Boolean {
    if (synchronized(operaAttemptLock) { operaAttemptInputsByOwner.isNotEmpty() }) {
        operaSaveErrorMessage.value = if (DesktopStrings.resolveTag(userPreferences.languageTag).startsWith("ru")) {
            "Дождитесь завершения подключения Opera, затем измените настройки."
        } else {
            "Wait for the Opera connection attempt to finish before changing settings."
        }
        return false
    }
    val updated = userPreferences.copy(operaRegion = region, operaSelection = selection, operaServerAddress = address)
    return saveLocalizedPreferenceChange(updated, "desktop_pref_opera", operaSaveErrorMessage)
}

internal fun DesktopAppState.selectOperaServerAddress(expectedRegion: String, address: String?): Boolean {
    if (userPreferences.operaRegion != expectedRegion) return false
    return saveOperaSettings(expectedRegion, userPreferences.operaSelection, address)
}

internal fun DesktopAppState.operaInputsForOwner(
    owner: DesktopEngineSwitch.Cancellation?,
): OperaAttemptInputs? = synchronized(operaAttemptLock) { owner?.let(operaAttemptInputsByOwner::get) }

internal fun DesktopAppState.operaUsedByAttempt(engineId: String): Boolean {
    if (engineId == DesktopEngineOption.OPERA.name) return true
    val policyEngine = desktopPolicyEngineIdForAttempt(engineId) ?: return false
    return "opera" in requiredPolicyEngineIds(policyEngine)
}
