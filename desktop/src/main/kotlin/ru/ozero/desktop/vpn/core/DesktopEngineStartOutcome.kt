package ru.ozero.desktop.vpn.core

sealed interface DesktopEngineStartOutcome {
    data object Started : DesktopEngineStartOutcome
    data object NotStarted : DesktopEngineStartOutcome
    data class Failed(
        val cleanupComplete: Boolean,
        val message: String = "",
    ) : DesktopEngineStartOutcome
}
