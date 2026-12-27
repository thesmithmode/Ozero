package ru.ozero.desktop

import ru.ozero.app.ui.HomeEnginePhase
import ru.ozero.app.ui.resolveHomeEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.enginescore.EngineId

internal data class DesktopHomeSwitchSelection(val engineId: String?, val from: String?)

internal fun shouldReplacePendingAutoSelection(previous: String?, selection: String?, pending: Boolean): Boolean =
    pending && previous == null && selection != null

internal fun homeSwitchTarget(
    previousSelection: String?,
    selection: String?,
    runningEngine: String?,
    sessionRunning: Boolean,
    priority: List<String>,
    available: (String) -> Boolean,
): String? {
    if (!sessionRunning || previousSelection == selection) return null
    val target = selection?.takeIf(available) ?: if (selection == null) {
        priority.firstOrNull(available)
    } else {
        null
    }
    return target?.takeUnless { it == (runningEngine ?: previousSelection) }
}

internal fun desktopHomeSelectedEngine(
    manualEngineId: String?,
    runtimeEngineId: String?,
    state: State,
): String? {
    fun engine(id: String?) = EngineId.entries.firstOrNull { it.name == id }
    val manual = engine(manualEngineId)
    val runtime = engine(runtimeEngineId)
    if (runtime == null) return manual?.name
    val phase = when (state) {
        State.STOPPED -> HomeEnginePhase.Idle
        State.STARTING -> HomeEnginePhase.Connecting
        State.ACTIVE_UNVERIFIED -> HomeEnginePhase.Probing
        State.VERIFIED -> HomeEnginePhase.Connected
        State.FAILED -> HomeEnginePhase.Failed
        State.STOPPING -> HomeEnginePhase.Disconnecting
    }
    val switchingTarget = manual?.takeIf {
        runtime != it && state in setOf(State.STARTING, State.ACTIVE_UNVERIFIED, State.VERIFIED)
    }
    return resolveHomeEngine(phase, runtime, switchingTarget, manual)?.name
}
