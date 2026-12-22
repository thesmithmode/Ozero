package ru.ozero.app.vpn

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode

class EngineSettingsRestartObserver(
    settingsFlow: Flow<SettingsModel>,
    private val vpnStateProvider: () -> TunnelState,
    private val onRestartConnected: suspend (Snapshot) -> Unit,
) {
    private var startupAcceptedSnapshot: Snapshot? = null

    data class Snapshot(
        val manualEngine: EngineId?,
        val byedpiWinningArgs: String?,
        val byedpiUseUiMode: Boolean,
        val ipv6Enabled: Boolean,
        val trafficMode: TrafficMode,
        val customDnsServers: List<String>,
        val engineAutoPriority: List<EngineId>?,
        val byedpiUiSettings: ByeDpiUiSettings = ByeDpiUiSettings.DEFAULT,
        val operaRegion: String = "EU",
        val operaSelection: String = "fastest",
        val operaServerAddress: String? = null,
        val gfVpnOptions: GfVpnOptions = GfVpnOptions(),
        val routingConfigJson: String? = null,
    )

    data class Trigger(val previous: Snapshot, val snapshot: Snapshot)

    val triggers: Flow<Trigger> = channelFlow {
        var baseline: Snapshot? = null
        var pending: Job? = null
        settingsFlow
            .map {
                Snapshot(
                    manualEngine = it.manualEngine,
                    byedpiWinningArgs = it.byedpiWinningArgs?.trim(),
                    byedpiUseUiMode = it.byedpiUseUiMode,
                    byedpiUiSettings = if (it.byedpiUseUiMode) {
                        it.byedpiUiSettings
                    } else {
                        ByeDpiUiSettings.DEFAULT
                    },
                    ipv6Enabled = it.ipv6Enabled,
                    trafficMode = it.trafficMode,
                    customDnsServers = it.customDnsServers,
                    engineAutoPriority = if (it.manualEngine == null) it.engineAutoPriority else null,
                    operaRegion = it.operaRegion,
                    operaSelection = it.operaSelection,
                    operaServerAddress = it.operaServerAddress,
                    gfVpnOptions = it.gfVpnOptions,
                    routingConfigJson = it.routingConfigJson,
                )
            }
            .distinctUntilChanged()
            .collect { snapshot ->
                val previous = baseline
                if (previous == null) {
                    baseline = snapshot
                    return@collect
                }
                pending?.cancel()
                pending = launch(start = CoroutineStart.UNDISPATCHED) {
                    delay(RESTART_DEBOUNCE_MS)
                    if (previous != snapshot) {
                        send(Trigger(previous = previous, snapshot = snapshot))
                    }
                    baseline = snapshot
                }
            }
    }

    suspend fun handle(trigger: Trigger) {
        val snapshot = trigger.snapshot
        val state = vpnStateProvider()
        if (state is TunnelState.Connected) {
            val sameSelection = snapshot.targetEngine() == state.engineId || trigger.keepsAutoCandidate(state.engineId)
            if (sameSelection && snapshot.sameRuntimeFor(state.engineId, trigger.previous)) {
                PersistentLoggers.debug(
                    TAG,
                    "settings snapshot ignored while connected: runtime unchanged for ${state.engineId}",
                )
                return
            }
            if (startupAcceptedSnapshot == snapshot) {
                PersistentLoggers.debug(
                    TAG,
                    "settings snapshot ignored while connected: startup snapshot already applied (${state.engineId})",
                )
                return
            }
            startupAcceptedSnapshot = null
            onRestartConnected(snapshot)
            return
        }
        val currentEngine: EngineId = when (state) {
            is TunnelState.Connecting -> state.engineId
            is TunnelState.Probing -> state.engineId ?: return
            else -> {
                startupAcceptedSnapshot = null
                return
            }
        }
        if (currentEngine == EngineId.OPERA && trigger.onlyCustomDnsChanged()) return
        if (startupAcceptedSnapshot == snapshot) return
        if (canAcceptStartupSnapshot(currentEngine, trigger)) {
            startupAcceptedSnapshot = snapshot
            return
        }
        startupAcceptedSnapshot = null
        onRestartConnected(snapshot)
    }

    private fun Trigger.keepsAutoCandidate(engine: EngineId): Boolean =
        snapshot.manualEngine == null &&
            previous.manualEngine == null &&
            snapshot.engineAutoPriority == previous.engineAutoPriority &&
            engine in snapshot.engineAutoPriority.orEmpty()

    private fun Trigger.onlyCustomDnsChanged(): Boolean =
        previous.copy(customDnsServers = snapshot.customDnsServers) == snapshot

    private fun Snapshot.targetEngine(): EngineId? = manualEngine ?: engineAutoPriority?.firstOrNull()

    private fun canAcceptStartupSnapshot(
        currentEngine: EngineId,
        trigger: Trigger,
    ): Boolean {
        if (trigger.snapshot.targetEngine() != currentEngine) return false
        if (trigger.previous.targetEngine() == currentEngine) return false
        if (!trigger.snapshot.sameRuntimeFor(currentEngine, trigger.previous)) return false
        return startupAcceptedSnapshot == null
    }

    private fun Snapshot.sameRuntimeFor(engineId: EngineId, other: Snapshot): Boolean {
        val transportMatches = ipv6Enabled == other.ipv6Enabled && trafficMode == other.trafficMode
        val dnsMatches = customDnsServers == other.customDnsServers
        val routingMatches = routingConfigJson == other.routingConfigJson
        val commonRuntimeMatches = transportMatches && dnsMatches && routingMatches
        return when (engineId) {
            EngineId.BYEDPI ->
                byedpiWinningArgs == other.byedpiWinningArgs &&
                    byedpiUseUiMode == other.byedpiUseUiMode &&
                    byedpiUiSettings == other.byedpiUiSettings &&
                    commonRuntimeMatches
            EngineId.OPERA ->
                operaRegion == other.operaRegion &&
                    operaSelection == other.operaSelection &&
                    operaServerAddress == other.operaServerAddress &&
                    transportMatches &&
                    routingMatches
            EngineId.GFVPN -> gfVpnOptions == other.gfVpnOptions && commonRuntimeMatches
            else -> commonRuntimeMatches
        }
    }

    internal companion object {
        const val TAG = "EngineSettingsRestartObserver"
        const val RESTART_DEBOUNCE_MS = 4000L
        const val RESTART_DEBOUNCE_MS_FOR_TESTS = RESTART_DEBOUNCE_MS
    }
}
