package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.ProbeResult
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong

class EngineWatchdogCoordinator(
    private val scope: CoroutineScope,
    private val healthMonitor: HealthMonitor,
    private val enginePlugins: Set<EnginePlugin>,
    private val tunnelController: TunnelController,
    private val chainOrchestrator: ChainOrchestrator,
    private val tunnelGateway: HevTunnelGateway,
    private val notificationFactory: OzeroNotificationFactory,
    private val tunFdRef: AtomicReference<ParcelFileDescriptor?>,
    private val lockdownStartupFdRef: AtomicReference<ParcelFileDescriptor?>,
    private val statsJobRef: AtomicReference<Job?>,
    private val stopping: AtomicBoolean,
    private val starting: AtomicBoolean,
    private val killswitchProvider: () -> Boolean,
    private val stopVpnRequest: (TunnelState.Failed) -> Unit,
    private val retryConfirmedFailure: (EngineId) -> Boolean = { false },
) {
    private val watcherGeneration = AtomicLong()
    private var retryingConnection: TunnelState.Connected? = null

    private val healthWatchJobRef = AtomicReference<Job?>(null)
    private val peerWatchJobRef = AtomicReference<Job?>(null)
    private val routedProbeWatchJobRef = AtomicReference<Job?>(null)
    private val stagnationWatchJobRef = AtomicReference<Job?>(null)

    fun startHealthKillswitchWatcher(engineId: EngineId) {
        healthWatchJobRef.getAndSet(null)?.cancel()
        val job = scope.launch {
            try {
                healthMonitor.status
                    .filter { it == HealthMonitor.Status.DEGRADED }
                    .first()
                if (killswitchProvider() && hasBlockingTunForKillswitch() && !stopping.get()) {
                    PersistentLoggers.warn(
                        TAG,
                        "health degraded → killswitch fire engine=$engineId",
                    )
                    enterKillswitchMode(engineId, "health degraded")
                } else {
                    PersistentLoggers.warn(
                        TAG,
                        "health degraded но killswitch off (cached=${killswitchProvider()}) — без partial-shutdown",
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                PersistentLoggers.warn(TAG, "health killswitch watcher threw: ${t.message}")
            }
        }
        healthWatchJobRef.set(job)
    }

    fun startPeerWatchdog(engineId: EngineId) {
        val generation = watcherGeneration.get()
        peerWatchJobRef.getAndSet(null)?.cancel()
        val plugin = enginePlugins.firstOrNull { it.id == engineId } ?: return
        val peerWatchdogPolicy = plugin.peerWatchdogPolicy()
        val job = scope.launch {
            try {
                var zeroPeersPolls = 0
                var consecutiveRecoverFailures = 0
                var hadPeers = false
                while (isActive) {
                    delay(PEER_WATCHDOG_POLL_MS)
                    val peers = plugin.stats().first().activeConnections
                    if (peers > 0) {
                        hadPeers = true
                        zeroPeersPolls = 0
                        consecutiveRecoverFailures = 0
                        continue
                    }
                    val timeoutMs = peerWatchdogPolicy.timeoutMs
                    if (!hadPeers && !peerWatchdogPolicy.recoverBeforeFirstPeer) continue
                    zeroPeersPolls += 1
                    if (zeroPeersPolls * PEER_WATCHDOG_POLL_MS < timeoutMs) continue
                    PersistentLoggers.warn(
                        TAG,
                        "peer watchdog: 0 peers ${timeoutMs / 1000}s → recover",
                    )
                    val result = runCatching { plugin.recover() }.getOrElse { t ->
                        if (t is CancellationException) throw t
                        EnginePlugin.RecoverResult.Failed("recover threw: ${t.message}")
                    }
                    ensureActive()
                    when (result) {
                        EnginePlugin.RecoverResult.Success -> {
                            zeroPeersPolls = 0
                            consecutiveRecoverFailures = 0
                        }
                        EnginePlugin.RecoverResult.NotSupported -> {
                            PersistentLoggers.warn(
                                TAG,
                                "recover NotSupported engine=$engineId — watchdog остановлен, " +
                                    "VPN продолжает работать (юзер увидит degraded indicator в UI и сам решит rebind)",
                            )
                            return@launch
                        }
                        is EnginePlugin.RecoverResult.Failed -> {
                            consecutiveRecoverFailures += 1
                            PersistentLoggers.warn(
                                TAG,
                                "recover failed: ${result.reason} " +
                                    "($consecutiveRecoverFailures/$PEER_WATCHDOG_MAX_FAILED_RECOVERS)",
                            )
                            if (consecutiveRecoverFailures >= PEER_WATCHDOG_MAX_FAILED_RECOVERS) {
                                handleFinalPeerFailure(engineId, generation, result.reason)
                                return@launch
                            }
                            zeroPeersPolls = 0
                        }
                    }
                    delay(PEER_WATCHDOG_RECOVER_GRACE_MS)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                PersistentLoggers.warn(TAG, "peer watchdog threw: ${t.message}")
            }
        }
        peerWatchJobRef.set(job)
    }

    private fun handleFinalPeerFailure(engineId: EngineId, generation: Long, reason: String) {
        if (generation != watcherGeneration.get() || stopping.get()) return
        if (!retryOnce(engineId)) {
            handleEngineFailure(engineId, "peer watchdog recover failed: $reason")
        }
    }

    fun startRoutedProbeWatchdog(engineId: EngineId, probeEngineId: EngineId = engineId) {
        val generation = watcherGeneration.get()
        routedProbeWatchJobRef.getAndSet(null)?.cancel()
        val plugin = enginePlugins.firstOrNull { it.id == probeEngineId } ?: return
        val job = scope.launch {
            try {
                watchRoutedProbes(engineId, plugin, generation)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                PersistentLoggers.warn(TAG, "routed probe watchdog threw: ${t.message}")
            }
        }
        routedProbeWatchJobRef.set(job)
    }

    private suspend fun CoroutineScope.watchRoutedProbes(engineId: EngineId, plugin: EnginePlugin, generation: Long) {
        var consecutiveFailures = 0
        while (isActive) {
            delay(ROUTED_PROBE_WATCHDOG_POLL_MS)
            val result = runCatching { plugin.probe() }.getOrElse { t ->
                if (t is CancellationException) throw t
                ProbeResult.Failure("probe threw: ${t.message}")
            }
            ensureActive()
            when (result) {
                is ProbeResult.Success -> consecutiveFailures = 0
                is ProbeResult.Failure -> {
                    consecutiveFailures += 1
                    if (handleRoutedProbeFailure(engineId, generation, consecutiveFailures, result)) return
                }
            }
        }
    }

    private fun handleRoutedProbeFailure(
        engineId: EngineId,
        generation: Long,
        consecutiveFailures: Int,
        result: ProbeResult.Failure,
    ): Boolean {
        PersistentLoggers.warn(
            TAG,
            "routed probe failed engine=$engineId " +
                "($consecutiveFailures/$ROUTED_PROBE_WATCHDOG_MAX_FAILURES): ${result.reason}",
        )
        if (consecutiveFailures < ROUTED_PROBE_WATCHDOG_MAX_FAILURES) return false
        if (generation != watcherGeneration.get() || stopping.get()) return true
        if (!retryOnce(engineId)) {
            handleEngineFailure(engineId, "routed probe failed: ${result.reason}")
        }
        return true
    }

    fun startStagnationWatchdog(engineId: EngineId) {
        stagnationWatchJobRef.getAndSet(null)?.cancel()
        val plugin = enginePlugins.firstOrNull { it.id == engineId } ?: return
        val job = scope.launch {
            try {
                watchStagnation(plugin)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                PersistentLoggers.warn(TAG, "stagnation watchdog threw: ${t.message}")
            }
        }
        stagnationWatchJobRef.set(job)
    }

    private suspend fun CoroutineScope.watchStagnation(plugin: EnginePlugin) {
        var consecutivePolls = 0
        while (isActive) {
            consecutivePolls = if (tunnelController.stagnant.value) consecutivePolls + 1 else 0
            if (consecutivePolls * STAGNATION_POLL_MS >= STAGNATION_RECOVER_THRESHOLD_MS) {
                if (!recoverStagnation(plugin)) return
                consecutivePolls = 0
                delay(STAGNATION_RECOVER_GRACE_MS)
            }
            delay(STAGNATION_POLL_MS)
        }
    }

    private suspend fun recoverStagnation(plugin: EnginePlugin): Boolean {
        PersistentLoggers.warn(
            TAG,
            "stagnation watchdog: traffic flat ${STAGNATION_RECOVER_THRESHOLD_MS / 1000}s → recover",
        )
        val result = runCatching { plugin.recover() }.getOrElse { t ->
            if (t is CancellationException) throw t
            EnginePlugin.RecoverResult.Failed("recover threw: ${t.message}")
        }
        return when (result) {
            EnginePlugin.RecoverResult.Success -> true
            EnginePlugin.RecoverResult.NotSupported -> false
            is EnginePlugin.RecoverResult.Failed -> {
                PersistentLoggers.warn(TAG, "stagnation recover failed: ${result.reason}")
                true
            }
        }
    }

    fun cancelWatchers() {
        watcherGeneration.incrementAndGet()
        healthWatchJobRef.getAndSet(null)?.cancel()
        peerWatchJobRef.getAndSet(null)?.cancel()
        routedProbeWatchJobRef.getAndSet(null)?.cancel()
        stagnationWatchJobRef.getAndSet(null)?.cancel()
    }

    fun handleEngineFailure(engineId: EngineId, reason: String): Boolean {
        if (stopping.get()) return false
        if (engineId == EngineId.SINGBOX && reason == "binder-died" && retryOnce(engineId)) return true
        val failureOwner = tunnelController.failureOwnership.capture()
        if (!isActiveEngine(engineId, failureOwner.state)) {
            PersistentLoggers.warn(TAG, "ignore inactive engine failure: engine=$engineId reason=$reason")
            return false
        }
        if (killswitchProvider() && hasBlockingTunForKillswitch()) {
            enterKillswitchMode(engineId, reason)
            return true
        } else {
            val failure = tunnelController.failureOwnership.record(failureOwner, engineId, reason) ?: return false
            stopVpnRequest(failure)
            return false
        }
    }

    @Synchronized
    private fun retryOnce(engineId: EngineId): Boolean {
        val connected = tunnelController.state.value as? TunnelState.Connected ?: return false
        if (connected.engineId != engineId || stopping.get()) return false
        // Binder death and a watchdog can report the same connection before cleanup changes its state.
        if (retryingConnection === connected) return true
        if (killswitchProvider() && !hasBlockingTunForKillswitch()) return false
        if (!retryConfirmedFailure(engineId)) return false
        retryingConnection = connected
        return true
    }

    private fun hasBlockingTun(): Boolean =
        tunFdRef.get() != null || lockdownStartupFdRef.get() != null

    private fun hasBlockingTunForKillswitch(): Boolean = hasBlockingTun()

    private fun isActiveEngine(engineId: EngineId, state: TunnelState): Boolean = when (state) {
        is TunnelState.Probing -> state.engineId == null || state.engineId == engineId
        is TunnelState.Connecting -> state.engineId == engineId
        is TunnelState.Connected -> state.engineId == engineId
        is TunnelState.Failed -> state.engineId == engineId
        else -> false
    }

    private fun enterKillswitchMode(engineId: EngineId, reason: String) {
        PersistentLoggers.warn(TAG, "killswitch engaging: engine=$engineId reason=$reason")
        tunnelController.onKillswitchEngaged(engineId, reason)
        statsJobRef.getAndSet(null)?.cancel()
        healthWatchJobRef.getAndSet(null)?.cancel()
        peerWatchJobRef.getAndSet(null)?.cancel()
        routedProbeWatchJobRef.getAndSet(null)?.cancel()
        stagnationWatchJobRef.getAndSet(null)?.cancel()
        scope.launch {
            runCatching { chainOrchestrator.stop() }
                .onFailure { t ->
                    PersistentLoggers.warn(TAG, "killswitch: chainOrchestrator.stop threw: ${t.message}")
                }
        }
        Thread({
            runCatching { tunnelGateway.stop() }
                .onFailure { t ->
                    PersistentLoggers.warn(TAG, "killswitch: tunnelGateway.stop threw: ${t.message}")
                }
        }, "ozero-killswitch-native-stop").also {
            it.isDaemon = true
            it.start()
        }
        runCatching { healthMonitor.stop() }
        notificationFactory.notifyStats("Killswitch активен — трафик заблокирован")
        starting.set(false)
    }

    companion object {
        private const val TAG = "EngineWatchdogCoordinator"
        const val PEER_WATCHDOG_POLL_MS = 5_000L
        const val PEER_WATCHDOG_TIMEOUT_MS = 30_000L
        const val PEER_WATCHDOG_RECOVER_GRACE_MS = 30_000L
        const val PEER_WATCHDOG_MAX_FAILED_RECOVERS = 3
        const val ROUTED_PROBE_WATCHDOG_POLL_MS = 30_000L
        const val ROUTED_PROBE_WATCHDOG_MAX_FAILURES = 3
        const val STAGNATION_POLL_MS = 10_000L
        const val STAGNATION_RECOVER_THRESHOLD_MS = 60_000L
        const val STAGNATION_RECOVER_GRACE_MS = 30_000L
    }
}
