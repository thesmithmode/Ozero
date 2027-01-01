package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ShutdownState(
    val tunFdRef: AtomicReference<ParcelFileDescriptor?>,
    val tunIfaceNameRef: AtomicReference<String?>,
    val lockdownStartupFdRef: AtomicReference<ParcelFileDescriptor?>,
    val sessionStartMsRef: AtomicReference<Long>,
    val sessionIdRef: AtomicReference<Long>,
    val startJobRef: AtomicReference<Job?>,
    val shutdownJobRef: AtomicReference<Job?>,
    val starting: AtomicBoolean,
    val stopping: AtomicBoolean,
    val stopSignal: AtomicBoolean,
    val elapsedAnchorRef: AtomicReference<SessionElapsedAnchor?> = AtomicReference(null),
    internal val sessionStartAccounting: SessionStartAccounting = SessionStartAccounting(
        sessionIdRef, sessionStartMsRef, elapsedAnchorRef,
    ),
)

class ShutdownCollaborators(
    val tunnelController: TunnelController,
    val healthMonitor: HealthMonitor,
    val chainOrchestrator: ChainOrchestrator,
    val tunnelGateway: HevTunnelGateway,
    val statsLogger: TunnelStatsLogger,
    val engineWatchdog: EngineWatchdogCoordinator,
    val sessionStatsRecorder: SessionStatsRecorder,
)

class ShutdownCoordinator(
    private val scope: CoroutineScope,
    private val deps: ShutdownCollaborators,
    private val state: ShutdownState,
    private val latestStartIdProvider: () -> Int,
    private val stopForegroundRequest: () -> Unit,
    private val stopSelfRequest: (Int) -> Unit,
    private val sessionEndWrites: SessionEndWriteQueue = SessionEndWriteQueue(scope),
) {
    private val activeStopGenerationRef = AtomicReference<AtomicInteger?>(null)

    @Synchronized
    fun stopVpn(callStopSelf: Boolean = true) {
        val stopRequestStartId = latestStartIdProvider()
        if (!state.stopping.compareAndSet(false, true)) {
            if (callStopSelf) {
                // Only STOP-like terminal requests advance the active generation. A newer START
                // merely changes latestStartIdProvider and therefore remains untouched by teardown.
                activeStopGenerationRef.get()?.set(stopRequestStartId)
                // A manual START may be waiting on this shutdown. A newer STOP wins.
                state.startJobRef.getAndSet(null)?.cancel()
            }
            return
        }

        val pendingStatus = if (deps.tunnelController.state.value is TunnelState.Failed) {
            SessionStatsRecorder.Status.FAILED
        } else {
            SessionStatsRecorder.Status.DISCONNECTED
        }
        val pendingClaimed = endPending(pendingStatus)
        beginShutdown(callStopSelf, stopRequestStartId, pendingClaimed = pendingClaimed)
    }

    @Synchronized
    internal fun stopVpnForFailure(expected: TunnelState.Failed, onAccepted: () -> Unit = {}) {
        val stopRequestStartId = latestStartIdProvider()
        var pendingClaimed = false
        val accepted = deps.tunnelController.failureOwnership.claimStop(expected) {
            state.stopping.compareAndSet(false, true).also {
                if (it) pendingClaimed = endPending(SessionStatsRecorder.Status.FAILED)
            }
        }
        if (!accepted) return
        onAccepted()
        beginShutdown(true, stopRequestStartId, expected, pendingClaimed)
    }

    private fun beginShutdown(
        callStopSelf: Boolean,
        stopRequestStartId: Int,
        failure: TunnelState.Failed? = null,
        pendingClaimed: Boolean,
    ) {
        val stopGeneration = AtomicInteger(if (callStopSelf) stopRequestStartId else NO_START_ID)
        activeStopGenerationRef.set(stopGeneration)
        state.stopSignal.set(true)
        PersistentLoggers.info(TAG, "stopVpn entry")
        runCatching { deps.tunnelController.onKillswitchReleased() }
        val priorState = failure ?: deps.tunnelController.state.value
        if (failure == null) deps.tunnelController.onDisconnecting()
        val interruptedStartup = state.startJobRef.getAndSet(null)
        interruptedStartup?.cancel()
        deps.statsLogger.cancel()
        deps.engineWatchdog.cancelWatchers()
        state.lockdownStartupFdRef.getAndSet(null)?.runCatching { close() }
        runCatching { deps.healthMonitor.stop() }
        val endStatus = if (priorState is TunnelState.Failed) {
            SessionStatsRecorder.Status.FAILED
        } else {
            SessionStatsRecorder.Status.DISCONNECTED
        }
        if (!pendingClaimed) recordSessionEnd(endStatus)
        val job = scope.launch {
            try {
                // Resource teardown must finish before stopSelf can trigger onDestroy. The terminal
                // startId is generation-local so a later shutdown cannot be consumed by this one.
                performShutdownWithStartup(
                    callStopSelf = false,
                    stopRequestStartId = stopRequestStartId,
                    interruptedStartup = interruptedStartup,
                )
            } finally {
                val terminalStopStartId = stopGeneration.get()
                if (terminalStopStartId != NO_START_ID) {
                    stopSelfRequest(terminalStopStartId)
                }
                activeStopGenerationRef.compareAndSet(stopGeneration, null)
            }
        }
        state.shutdownJobRef.set(job)
    }

    suspend fun performShutdown(
        callStopSelf: Boolean = true,
        stopRequestStartId: Int? = null,
    ) {
        val status = if (deps.tunnelController.state.value is TunnelState.Failed) {
            SessionStatsRecorder.Status.FAILED
        } else {
            SessionStatsRecorder.Status.DISCONNECTED
        }
        recordSessionEnd(status)
        performShutdownWithStartup(callStopSelf, stopRequestStartId, state.startJobRef.getAndSet(null))
    }

    private suspend fun performShutdownWithStartup(
        callStopSelf: Boolean,
        stopRequestStartId: Int?,
        interruptedStartup: Job?,
    ) {
        PersistentLoggers.info(TAG, "performShutdown begin")
        try {
            deps.statsLogger.cancel()
            cancelStartBeforeStopPass(interruptedStartup)

            val chainStopJob = scope.launch {
                runCatching { deps.chainOrchestrator.stop() }
                    .onFailure { PersistentLoggers.warn(TAG, "chainOrchestrator.stop threw: ${it.message}") }
            }
            val nativeStopped = CompletableDeferred<Unit>()
            val nativeStopThread = Thread({
                runCatching { deps.tunnelGateway.stop() }
                    .onFailure { PersistentLoggers.warn(TAG, "tunnelGateway.stop threw: ${it.message}") }
                nativeStopped.complete(Unit)
            }, "ozero-native-stop").also {
                it.isDaemon = true
                it.start()
            }
            val stopStart = System.currentTimeMillis()
            val chainOk = withTimeoutOrNull(PARALLEL_STOP_TIMEOUT_MS) { chainStopJob.join() }
            if (chainOk == null) {
                PersistentLoggers.warn(TAG, "chainOrchestrator.stop hung > ${PARALLEL_STOP_TIMEOUT_MS}ms")
                ServiceTeardownBarrier.track(chainStopJob)
            } else {
                Log.i(TAG, "chainOrchestrator.stop completed")
            }
            val remaining = PARALLEL_STOP_TIMEOUT_MS - (System.currentTimeMillis() - stopStart)
            if (remaining > 0) nativeStopThread.join(remaining)
            if (nativeStopThread.isAlive) {
                PersistentLoggers.warn(TAG, "native tunnel stop hung — abandon thread")
            } else {
                Log.i(TAG, "native tunnel stop completed")
            }

            runCatching { state.lockdownStartupFdRef.getAndSet(null)?.close() }
                .onFailure { PersistentLoggers.warn(TAG, "lockdownStartupFd.close threw: ${it.message}") }
            closeOwnedTun(interruptedStartup, nativeStopped)
            // The service can finish stopping while the process barrier retains
            // ownership of native cleanup until it actually completes.
            if (!nativeStopped.isCompleted) ServiceTeardownBarrier.enqueue { nativeStopped.await() }
        } finally {
            deps.tunnelController.reset()
            val queuedStart = state.startJobRef.get()?.isCompleted == false
            if (!queuedStart) state.starting.set(false)
            state.stopping.set(false)
            state.stopSignal.set(false)
            state.tunIfaceNameRef.set(null)
            // A later START has already promoted the very same service. Do not demote
            // its notification while its start job is waiting for this shutdown.
            if (!queuedStart) stopForegroundRequest()
            if (callStopSelf) stopSelfRequest(stopRequestStartId ?: latestStartIdProvider())
            PersistentLoggers.info(TAG, "performShutdown end")
        }
    }

    private fun closeOwnedTun(interruptedStartup: Job?, nativeStopped: Job) {
        val ownedFd = state.tunFdRef.getAndSet(null) ?: return
        val close = {
            runCatching { ownedFd.close() }
                .onFailure { PersistentLoggers.warn(TAG, "tunFd.close threw: ${it.message}") }
            Unit
        }
        // A timed-out JNI call may still use the raw fd. Never close a replacement session's fd.
        nativeStopped.invokeOnCompletion {
            if (interruptedStartup == null) close() else interruptedStartup.invokeOnCompletion { close() }
        }
    }

    private suspend fun cancelStartBeforeStopPass(startJob: Job?) {
        if (startJob == null) return
        val joined = withTimeoutOrNull(PARALLEL_STOP_TIMEOUT_MS) { startJob.cancelAndJoin() }
        if (joined == null) {
            PersistentLoggers.warn(TAG, "start sequence cancel hung > ${PARALLEL_STOP_TIMEOUT_MS}ms")
            ServiceTeardownBarrier.track(startJob)
        }
    }

    private fun endPending(status: SessionStatsRecorder.Status): Boolean =
        state.sessionStartAccounting.endPending(deps.sessionStatsRecorder, deps.tunnelController, status)

    private fun recordSessionEnd(status: SessionStatsRecorder.Status) {
        if (endPending(status)) return
        val record = deps.sessionStatsRecorder.claimSessionEnd(
            state.sessionIdRef, state.sessionStartMsRef, deps.tunnelController, status, state.elapsedAnchorRef,
        ) ?: return
        sessionEndWrites.submit(record)
    }

    companion object {
        private const val TAG = "ShutdownCoordinator"
        private const val NO_START_ID = -1
        const val PARALLEL_STOP_TIMEOUT_MS = 4_000L
    }
}
