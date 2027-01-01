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
import ru.ozero.desktop.settings.DesktopTrafficHistoryRead
import ru.ozero.desktop.settings.DesktopTrafficSessionObservation
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.settings.DesktopTrafficSessionRecorder
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.standaloneByeDpiTrafficHistoryPhase
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.WindowsTunTrafficSampler

internal interface DesktopByeDpiTrafficSource {
    val selectedEngineId: String?
    val tunnelInterfaceName: String
}

internal data class DesktopTrafficHistoryUpdate(
    val liveTraffic: DesktopLiveTraffic?,
    val historyRead: DesktopTrafficHistoryRead? = null,
    val errorChanged: Boolean = false,
    val error: String? = null,
) {
    val sessions get() = historyRead?.sessions
}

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
    private val windowsHost: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
    private val windowsSampler: WindowsTunTrafficSampler = WindowsTunTrafficSampler(),
) {
    private var liveTraffic = DesktopLiveTraffic.EMPTY
    private class WarpRun(val startedAt: Long, val elapsedStartedAt: Long?) {
        var id: String? = null
        var lastCheckpointAt: Long = startedAt
        var checkpointFailedAt: Long? = null
        var counters: Pair<Long, Long>? = null
        var checkpointedCounters: Pair<Long, Long>? = null
    }

    private var warpRun: WarpRun? = null
    private var pendingWarpPublication = false
    private var lastWarpWriteFailure: Long? = null
    private var liveTrafficSource: String? = null
    private var liveTrafficStartedElapsedMs: Long? = null
    private var tunnelSessionSequence = 0L
    private var activeTunnelSessionId: Long? = null
    private var warpSessions: DesktopTrafficHistoryRead? = null
    private var errorChanged = false
    private var error: String? = null

    fun observe(
        snapshots: DesktopEngineSnapshots,
        now: Long,
        elapsedNow: Long? = null,
    ): DesktopTrafficHistoryUpdate {
        errorChanged = false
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
        val tunnel = sampleTunnelTraffic(warpOpen, policy.phase, policyEngineId, byeDpiPhase, elapsedNow)
        val windowsWarp = windowsHost && policyEngineId == "WARP"
        val warpTraffic = if (windowsWarp) tunnel.policyTraffic else null
        val measuredWarp = if (warpTraffic != null) {
            warp.copy(receivedBytes = warpTraffic.first, sentBytes = warpTraffic.second)
        } else {
            warp
        }
        recordWarp(measuredWarp, warpActive, warpOpen, now, elapsedNow)
        val received = measuredWarp.receivedBytes
        val sent = measuredWarp.sentBytes
        liveTraffic = when {
            warpActive && received != null && sent != null ->
                history.recordLive(now, received, sent, warpRun?.elapsedStartedAt)
            !warpOpen && tunnel.sample != null ->
                history.recordLive(now, tunnel.sample.first, tunnel.sample.second, liveTrafficStartedElapsedMs)
            liveTraffic !== DesktopLiveTraffic.EMPTY -> history.reset()
            else -> liveTraffic
        }
        val finished = runCatching {
            recorder.observe(
                observations = observations(
                    snapshots,
                    if (windowsWarp) DesktopTrafficSessionPhase.STOPPED else policy.phase,
                    policyEngineId,
                    byeDpiPhase,
                    tunnel.linuxInterface,
                    tunnel.linuxTraffic,
                    tunnel.policyTraffic,
                ),
                now = now,
                elapsedNow = elapsedNow,
            )
        }.onFailure { fail("Не удалось сохранить историю desktop-сессий.") }.getOrDefault(false)
        var sessions: DesktopTrafficHistoryRead? = null
        if (finished) {
            runCatching { store.loadForPublication() }
                .onSuccess {
                    sessions = it
                    clearError()
                }
                .onFailure { fail("Не удалось обновить историю desktop-сессий.") }
        }
        return DesktopTrafficHistoryUpdate(
            liveTraffic = liveTraffic.takeIf { it !== before },
            historyRead = sessions ?: warpSessions,
            errorChanged = errorChanged,
            error = error.takeIf { errorChanged },
        ).also { warpSessions = null }
    }

    private data class TunnelTraffic(
        val linuxInterface: String?,
        val linuxTraffic: DesktopLinuxTrafficSample?,
        val sample: Pair<Long, Long>?,
        val policyTraffic: Pair<Long, Long>?,
    )

    private fun sampleTunnelTraffic(
        warpOpen: Boolean,
        policyPhase: DesktopTrafficSessionPhase,
        policyEngineId: String,
        byeDpiPhase: DesktopTrafficSessionPhase,
        elapsedNow: Long?,
    ): TunnelTraffic {
        val linuxSession = when {
            !linuxHost || warpOpen -> null
            policyPhase == DesktopTrafficSessionPhase.ACTIVE ->
                "policy:$policyEngineId:${RoutePlan.SINGBOX_LINUX_INTERFACE}"
            byeDpiPhase == DesktopTrafficSessionPhase.ACTIVE ->
                "byedpi:${byeDpi.selectedEngineId}:${byeDpi.tunnelInterfaceName}"
            else -> null
        }
        val linuxInterface = linuxSession?.substringAfterLast(':')
        val windowsInterface = RoutePlan.SINGBOX_WINDOWS_INTERFACE.takeIf {
            windowsHost &&
                (!warpOpen || policyEngineId == "WARP") &&
                policyPhase == DesktopTrafficSessionPhase.ACTIVE
        }
        val windowsSession = windowsInterface?.let { "policy:$policyEngineId:$it" }
        val source = windowsSession ?: if (warpOpen) "warp" else linuxSession
        if (liveTrafficSource != source) {
            liveTrafficSource = source
            liveTrafficStartedElapsedMs = elapsedNow.takeIf { source != null }
            liveTraffic = history.reset()
            sampler.reset()
            windowsSampler.reset()
            activeTunnelSessionId = (linuxInterface ?: windowsInterface)?.let { ++tunnelSessionSequence }
        }
        val linuxTraffic = linuxInterface?.let { name -> activeTunnelSessionId?.let { sampler.sample(it, name) } }
        val windowsTraffic = windowsInterface?.let { name ->
            activeTunnelSessionId?.let { windowsSampler.sample(it, name) }
        }
        val trafficSample = linuxTraffic?.let { it.receivedBytes to it.sentBytes }
            ?: windowsTraffic?.let { it.receivedBytes to it.sentBytes }
        val policyTraffic = windowsTraffic?.let { it.receivedBytes to it.sentBytes }
            ?: linuxTraffic?.takeIf { linuxInterface == RoutePlan.SINGBOX_LINUX_INTERFACE }
                ?.let { it.receivedBytes to it.sentBytes }
        return TunnelTraffic(linuxInterface, linuxTraffic, trafficSample, policyTraffic)
    }

    private fun recordWarp(
        warp: DesktopWarpConnection.Snapshot,
        active: Boolean,
        open: Boolean,
        now: Long,
        elapsedNow: Long?,
    ) {
        if (active && warpRun == null) warpRun = WarpRun(now, elapsedNow)
        val run = warpRun
        val sample = run != null && open && rememberWarpCounters(run, warp)
        val failed = warp.state == DesktopWarpConnection.State.FAILED
        if (run != null && (failed || warp.state == DesktopWarpConnection.State.STOPPED)) {
            // Detach on the observed boundary, even if the file is still unwritable.
            run.id?.let {
                store.warpTerminal.remember(it, now, failed, elapsedEndedAt = elapsedNow)
                pendingWarpPublication = true
            }
            warpRun = null
            if (!pendingWarpPublication) lastWarpWriteFailure = null
        }
        if (inWarpWriteCooldown(lastWarpWriteFailure, now)) return
        // Only one durable session can await finalization. Never feed it the next run's samples.
        if (pendingWarpPublication && !finishWarp(now)) return
        val current = warpRun ?: return
        if (!open) return
        val newlyOpened = current.id == null
        val id = current.id ?: startWarp(current, now) ?: return
        writeWarpCounters(current, id, now, sample || newlyOpened)
    }

    private fun writeWarpCounters(current: WarpRun, id: String, now: Long, hasSample: Boolean) {
        val counters = current.counters ?: return
        val previousFailure = current.checkpointFailedAt
        val checkpoint = if (previousFailure != null) {
            !inWarpWriteCooldown(previousFailure, now)
        } else {
            now - current.lastCheckpointAt >= checkpointMillis
        }
        // The next poll may have no sample. Flush the last complete pair when due, not once per idle interval.
        if (counters == current.checkpointedCounters || (!hasSample && !checkpoint)) return
        runCatching {
            store.updateTraffic(id, counters.first, counters.second, persistNow = false)
            if (checkpoint) store.checkpoint()
        }.onSuccess {
            if (checkpoint) {
                current.lastCheckpointAt = now
                current.checkpointedCounters = counters
                current.checkpointFailedAt = null
                if (previousFailure != null && error == WARP_COUNTERS_ERROR) clearError()
            }
        }.onFailure {
            if (checkpoint) current.checkpointFailedAt = now
            fail(WARP_COUNTERS_ERROR)
        }
    }

    private fun inWarpWriteCooldown(lastFailure: Long?, now: Long): Boolean =
        lastFailure != null && now - lastFailure in 0L until WARP_RETRY_MS

    private fun rememberWarpCounters(run: WarpRun, warp: DesktopWarpConnection.Snapshot): Boolean {
        val received = warp.receivedBytes ?: return false
        val sent = warp.sentBytes ?: return false
        if (received < 0 || sent < 0) {
            fail(WARP_COUNTERS_ERROR)
            return false
        }
        val previous = run.counters
        run.counters = maxOf(previous?.first ?: 0L, received) to maxOf(previous?.second ?: 0L, sent)
        return true
    }

    private fun startWarp(run: WarpRun, now: Long): String? =
        runCatching { store.startSession("WARP", run.startedAt, elapsedStartedAt = run.elapsedStartedAt) }
            .onSuccess {
                run.id = it
                run.lastCheckpointAt = now
                lastWarpWriteFailure = null
                clearError()
            }.onFailure {
                lastWarpWriteFailure = now
                fail("Не удалось сохранить WARP-сессию в истории статистики.")
            }.getOrNull()

    private fun finishWarp(now: Long): Boolean =
        runCatching {
            store.warpTerminal.flush()
            store.loadForPublication()
        }.onSuccess {
            warpSessions = it
            pendingWarpPublication = false
            lastWarpWriteFailure = null
            clearError()
        }.onFailure {
            lastWarpWriteFailure = now
            fail("Не удалось завершить WARP-сессию в истории статистики.")
        }.isSuccess

    private fun observations(
        snapshots: DesktopEngineSnapshots,
        policyPhase: DesktopTrafficSessionPhase,
        policyEngineId: String,
        byeDpiPhase: DesktopTrafficSessionPhase,
        linuxInterface: String?,
        linuxTraffic: DesktopLinuxTrafficSample?,
        policyTraffic: Pair<Long, Long>?,
    ): List<DesktopTrafficSessionObservation> {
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
                receivedBytes = policyTraffic?.first,
                sentBytes = policyTraffic?.second,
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
        const val WARP_COUNTERS_ERROR = "Не удалось сохранить счётчики WARP в истории статистики."
        const val WARP_RETRY_MS = 2_000L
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
