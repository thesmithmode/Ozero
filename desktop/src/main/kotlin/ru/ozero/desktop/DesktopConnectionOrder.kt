package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopUserPreferences

internal class DesktopConnectionOrder(
    val priority: List<String>,
    val manualEngineId: String? = null,
    val retryGuard: DesktopEngineSwitch.RetryGuard? = null,
    val recovery: DesktopAutoRecovery? = null,
) {
    val allowFallback: Boolean get() = manualEngineId == null && recovery == null

    companion object {
        fun initial(preferences: DesktopUserPreferences): DesktopConnectionOrder {
            val manual = preferences.effectiveManualEngineId()
            return DesktopConnectionOrder(manual?.let(::listOf) ?: preferences.engineAutoPriority.toList(), manual)
        }

        fun resume(recovery: DesktopAutoRecovery) = DesktopConnectionOrder(
            priority = listOf(recovery.next),
            retryGuard = DesktopEngineSwitch.RetryGuard(recovery.previous.owner, emptySet()),
            recovery = recovery,
        )
    }
}
