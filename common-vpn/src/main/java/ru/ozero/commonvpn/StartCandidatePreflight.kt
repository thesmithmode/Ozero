package ru.ozero.commonvpn

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePreflight
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.SocketProtector

internal class StartCandidatePreflight(
    private val deps: StartSequenceCollaborators,
    private val state: StartSequenceState,
) {
    suspend fun filter(candidates: List<Pair<EngineId, EngineConfig>>): List<Pair<EngineId, EngineConfig>> {
        val accepted = mutableListOf<Pair<EngineId, EngineConfig>>()
        for ((id, config) in candidates) {
            if (state.stopping.get()) return emptyList()
            val plugin = deps.enginePlugins.first { it.id == id }
            val preflight = plugin.preflight()
            if (preflight == null) {
                Log.i(TAG, "auto-mode preflight skip (null) engine=$id")
                accepted += id to config
                continue
            }
            deps.tunnelController.onProbing(id)
            val result = withTimeoutOrNull(StartSequenceCoordinator.PREFLIGHT_HARD_TIMEOUT_MS) {
                try {
                    preflight.probe(SocketProtector { _ -> true })
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    EnginePreflight.Result.Fail("preflight threw: ${failure.message}")
                }
            } ?: EnginePreflight.Result.Fail("preflight hard-timeout")
            when (result) {
                is EnginePreflight.Result.Ok -> {
                    Log.i(TAG, "auto-mode preflight OK engine=$id")
                    accepted += id to config
                }
                is EnginePreflight.Result.Fail -> {
                    PersistentLoggers.warn(TAG, "auto-mode preflight FAIL engine=$id reason=${result.reason}")
                }
            }
        }
        return accepted
    }

    private companion object {
        const val TAG = "StartSequenceCoordinator"
    }
}
