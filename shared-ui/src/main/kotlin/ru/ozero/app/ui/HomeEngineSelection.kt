package ru.ozero.app.ui

import ru.ozero.enginescore.EngineId

enum class HomeEnginePhase { Idle, Probing, Connecting, Connected, Failed, Disconnecting }

fun resolveHomeEngine(
    phase: HomeEnginePhase,
    runtimeEngine: EngineId?,
    switchingTarget: EngineId?,
    manualEngine: EngineId?,
): EngineId? = switchingTarget ?: when (phase) {
    HomeEnginePhase.Probing -> runtimeEngine ?: manualEngine
    HomeEnginePhase.Connecting, HomeEnginePhase.Connected, HomeEnginePhase.Failed -> runtimeEngine
    HomeEnginePhase.Idle, HomeEnginePhase.Disconnecting -> manualEngine
}
