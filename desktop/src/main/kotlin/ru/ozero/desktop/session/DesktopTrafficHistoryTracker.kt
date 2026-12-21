package ru.ozero.desktop.session

import ru.ozero.desktop.PolicyTrafficHistoryGate
import ru.ozero.desktop.engines.linux.DesktopLinuxTrafficSample
import ru.ozero.desktop.engines.linux.DesktopLinuxTrafficSampler
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.policyTrafficHistoryEngineId
import ru.ozero.desktop.routedPolicyEngineIsVerified
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DesktopSpeedHistory
import ru.ozero.desktop.settings.DesktopTrafficSession
import ru.ozero.desktop.settings.DesktopTrafficSessionObservation
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.settings.DesktopTrafficSessionRecorder
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.standaloneByeDpiTrafficHistoryPhase
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutePlan

internal interface DesktopByeDpiTrafficSource {
    val selectedEngineId: String?
    val tunnelInterfaceName: String
}

internal data class DesktopTrafficHistoryUpdate(
    val liveTraffic: DesktopLiveTraffic?,
    val sessions: List<DesktopTrafficSession>? = null,
    val errorChanged: Boolean = false,
    val error: String? = null,
)

/** Persists traffic history for every engine; called from one background coroutine only. */
internal class DesktopTrafficHistoryTracker(
    private val store: DesktopTrafficStatsStore,
    private val recorder: DesktopTrafficSessionRecorder,
    private val byeDpi: DesktopByeDpiTrafficSource,
    private val linuxHost: Boolean,
    private val sampler: DesktopLinuxTrafficSampler = DesktopLinuxTrafficSampler(),
    private val gate: PolicyTrafficHistoryGate = PolicyTrafficHistoryGate(),
    private val history: DesktopSpeedHistory = DesktopSpeedHistory(),
    private val checkpointMillis: Long = CHECKPOINT_MS,
) {
    private var liveTraffic = DesktopLiveTraffic.EMPTY
    private var warpSessionId: String? = null
    private var warpStartAttempted = false
    private var lastCheckpointAt = 0L
    private var liveTrafficSource: String? = null
    private var linuxSessionSequence = 0L
    private var activeLinuxSessionId: Long? = null
    private var warpSessions: List<DesktopTrafficSession>? = null
    private var errorChanged = false
    private var error: String? = null

    fun observe(snapshots: DesktopEngineSnapshots, now: Long): DesktopTrafficHistoryUpdate {
        errorChanged = false
        error = null
        val before = liveTraffic
        val proxy = snapshots.proxy
        val policy = gate.observe(
            engineId = proxy.engineId,
            state = proxy.state,
            routedEngineVerified = routedPolicyEngineIsVerified(
                engineId = proxy.engineId,
                fptnVerified = snapshots.fptn.state == DesktopVpnController.State.VERIFIED,
                urNetworkVerified = snapshots.urNetwork.state == UrnetworkDesktopConnection.State.VERIFIED,
            ),
        )
        val policyEngineId = policyTrafficHistoryEngineId(policy.engineId)
        val byeDpiPhase = standaloneByeDpiTrafficHistoryPhase(
            activePolicyEngineId = proxy.engineId,
            standalonePhase = snapshots.byeDpiState.trafficSessionPhase(),
        )
        val warp = snapshots.warp
        val warpActive = warp.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED ||
            warp.state == DesktopWarpConnection.State.VERIFIED
        val warpOpen = warpActive || warp.state == DesktopWarpConnection.State.STOPPING
        val linuxSession = when {
            !linuxHost || warpOpen -> null
            policy.phase == DesktopTrafficSessionPhase.ACTIVE ->
                "policy:$policyEngineId:${RoutePlan.SINGBOX_LINUX_INTERFACE}"
            byeDpiPhase == DesktopTrafficSessionPhase.ACTIVE ->
                "byedpi:${byeDpi.selectedEngineId}:${byeDpi.tunnelInterfaceName}"
            else -> null
        }
        val linuxInterface = linuxSession?.substringAfterLast(':')
        val source = if (warpOpen) "warp" else linuxSession
        if (liveTrafficSource != source) {
            liveTrafficSource = source
            liveTraffic = history.reset()
            sampler.reset()
            activeLinuxSessionId = linuxInterface?.let { ++linuxSessionSequence }
        }
        val linuxTraffic = linuxInterface?.let { name -> activeLinuxSessionId?.let { sampler.sample(it, name) } }
        recordWarp(warp, warpActive, warpOpen, now)
        val received = warp.receivedBytes
        val sent = warp.sentBytes
        liveTraffic = when {
            warpActive && received != null && sent != null -> history.record(now, received, sent)
            !warpOpen && linuxTraffic != null ->
                history.record(now, linuxTraffic.receivedBytes, linuxTraffic.sentBytes)
            !warpOpen && liveTraffic !== DesktopLiveTraffic.EMPTY -> history.reset()
            else -> liveTraffic
        }
        val finished = runCatching {
            recorder.observe(
                observations = observations(
                    snapshots,
                    policy.phase,
                    policyEngineId,
                    byeDpiPhase,
                    linuxInterface,
                    linuxTraffic,
                ),
                now = now,
            )
        }.onFailure { fail("Не удалось сохранить историю desktop-сессий.") }.getOrDefault(false)
        var sessions: List<DesktopTrafficSession>? = null
        if (finished) {
            runCatching { store.load() }
                .onSuccess {
                    sessions = it
                    clearError()
                }
                .onFailure { fail("Не удалось обновить историю desktop-сессий.") }
        }
        return DesktopTrafficHistoryUpdate(
            liveTraffic = liveTraffic.takeIf { it !== before },
            sessions = sessions ?: warpSessions,
            errorChanged = errorChanged,
            error = error,
        ).also { warpSessions = null }
    }

    private fun recordWarp(warp: DesktopWarpConnection.Snapshot, active: Boolean, open: Boolean, now: Long) {
        if (active && warpSessionId == null && !warpStartAttempted) {
            warpStartAttempted = true
            runCatching { store.startSession("WARP", now) }
                .onSuccess {
                    warpSessionId = it
                    lastCheckpointAt = now
                    clearError()
                }
                .onFailure { fail("Не удалось сохранить WARP-сессию в истории статистики.") }
        }
        val id = warpSessionId
        val received = warp.receivedBytes
        val sent = warp.sentBytes
        val stopped = warp.state == DesktopWarpConnection.State.STOPPED ||
            warp.state == DesktopWarpConnection.State.FAILED
        val counters = if (received != null && sent != null) received to sent else null
        if (id != null && open && counters != null) {
            val checkpoint = now - lastCheckpointAt >= checkpointMillis
            runCatching {
                store.updateTraffic(id, counters.first, counters.second, persistNow = false)
                if (checkpoint) store.checkpoint()
            }.onSuccess { if (checkpoint) lastCheckpointAt = now }
                .onFailure { fail("Не удалось сохранить счётчики WARP в истории статистики.") }
        } else if (id != null && stopped) {
            runCatching {
                store.finishSession(id = id, endedAt = now, failed = warp.state == DesktopWarpConnection.State.FAILED)
                store.load()
            }.onSuccess {
                warpSessions = it
                clearError()
                warpSessionId = null
            }
                .onFailure { fail("Не удалось завершить WARP-сессию в истории статистики.") }
        }
        if (!active && warpSessionId == null && stopped) warpStartAttempted = false
    }

    private fun observations(
        snapshots: DesktopEngineSnapshots,
        policyPhase: DesktopTrafficSessionPhase,
        policyEngineId: String,
        byeDpiPhase: DesktopTrafficSessionPhase,
        linuxInterface: String?,
        linuxTraffic: DesktopLinuxTrafficSample?,
    ): List<DesktopTrafficSessionObservation> {
        val policyTraffic = linuxTraffic?.takeIf { linuxInterface == RoutePlan.SINGBOX_LINUX_INTERFACE }
        val byeDpiTraffic = linuxTraffic?.takeIf { linuxInterface == byeDpi.tunnelInterfaceName }
        return listOf(
            DesktopTrafficSessionObservation(
                sourceId = "singbox",
                engineId = "SINGBOX",
                phase = snapshots.singbox.state.trafficSessionPhase(),
            ),
            DesktopTrafficSessionObservation(
                sourceId = "proxy",
                engineId = policyEngineId,
                phase = if (snapshots.proxy.disconnecting) DesktopTrafficSessionPhase.STOPPING else policyPhase,
                receivedBytes = policyTraffic?.receivedBytes,
                sentBytes = policyTraffic?.sentBytes,
            ),
            DesktopTrafficSessionObservation(
                sourceId = "byedpi",
                engineId = "BYEDPI",
                phase = byeDpiPhase,
                receivedBytes = byeDpiTraffic?.receivedBytes,
                sentBytes = byeDpiTraffic?.sentBytes,
            ),
        )
    }

    private fun fail(message: String) {
        errorChanged = true
        error = message
    }

    private fun clearError() {
        errorChanged = true
        error = null
    }

    private companion object {
        const val CHECKPOINT_MS = 15_000L
    }
}

internal fun DesktopVpnController.State.trafficSessionPhase(): DesktopTrafficSessionPhase = when (this) {
    DesktopVpnController.State.ACTIVE_UNVERIFIED,
    DesktopVpnController.State.VERIFIED -> DesktopTrafficSessionPhase.ACTIVE
    DesktopVpnController.State.STOPPING -> DesktopTrafficSessionPhase.STOPPING
    DesktopVpnController.State.STOPPED -> DesktopTrafficSessionPhase.STOPPED
    DesktopVpnController.State.FAILED -> DesktopTrafficSessionPhase.FAILED
    DesktopVpnController.State.STARTING -> DesktopTrafficSessionPhase.STARTING
}
