package ru.ozero.commonvpn

import ru.ozero.commonvpn.split.SplitTunnelConfig
import ru.ozero.enginescore.EngineAttemptHistory
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode

internal data class AutoRound(
    val engine: EngineId,
    val remaining: List<Pair<EngineId, EngineConfig>>,
    val settings: SettingsModel,
    val split: SplitTunnelConfig,
    val mode: TrafficMode,
    val killswitch: Boolean,
    val network: Any?,
    val revision: Long,
)

internal class StartRetryState(
    private val deps: StartSequenceCollaborators,
    private val state: StartSequenceState,
    private val tunEstablisher: StartTunEstablisher,
    private val chainRuntime: StartChainRuntime,
    private val stopVpnRequest: () -> Unit,
    private val attemptHistory: EngineAttemptHistory?,
    private val physicalNetwork: () -> Any?,
    private val configRevision: () -> Long,
    private val vpnPermissionGranted: () -> Boolean,
    private val readSettings: suspend () -> SettingsModel?,
) {
    fun recordCandidateFailure(engineId: EngineId, network: Any?, revision: Long, candidateEngineFailed: Boolean) {
        if (network == null || !candidateEngineFailed || !chainRuntime.cleanupConfirmed) return
        if (configRevision() == revision && physicalNetwork() == network) {
            attemptHistory?.recordIfCurrent(revision, configRevision, network, engineId, false)
        }
    }

    suspend fun handleTerminalTunFailure(
        engineId: EngineId,
        killswitch: Boolean,
        manualEngine: EngineId?,
        isLast: Boolean,
    ): Boolean {
        if (!terminalTunFailure(killswitch, manualEngine)) return false
        if (!isLast && !deps.engineWatchdog.handleEngineFailure(engineId, "VPN interface unavailable")) {
            stopVpnRequest()
        }
        return true
    }

    private fun terminalTunFailure(killswitch: Boolean, manualEngine: EngineId?): Boolean {
        if (!tunEstablisher.terminalFailure) return false
        return killswitch || manualEngine != null || !runCatching(vpnPermissionGranted).getOrDefault(false)
    }

    suspend fun canRetryAuto(settings: SettingsModel, network: Any?, revision: Long): Boolean {
        val latest = readSettings()
        val unchanged = sameAutoSettings(latest, settings)
        val permissionLost = tunEstablisher.terminalFailure && !runCatching(vpnPermissionGranted).getOrDefault(false)
        if (permissionLost || configRevision() != revision) return false
        val networkStable = network == null || physicalNetwork() == network
        return unchanged && networkStable && !state.stopping.get()
    }

    suspend fun retryAllowed(engineId: EngineId, round: AutoRound, network: Any, cleaned: Boolean): Boolean {
        if (canRetryAuto(round.settings, network, round.revision)) return true
        if (state.stopping.get()) return false
        if (cleaned) deps.tunnelController.onProbing(engineId)
        deps.engineWatchdog.handleEngineFailure(engineId, "automatic retry interrupted")
        return false
    }
}
