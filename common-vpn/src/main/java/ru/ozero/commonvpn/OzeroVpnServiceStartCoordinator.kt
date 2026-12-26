package ru.ozero.commonvpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.enginescore.PersistentLoggers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class OzeroVpnServiceStartCoordinator(
    private val deps: Dependencies,
) {
    private var latestStart: Job? = null

    @Synchronized
    fun start(explicit: Boolean = false) {
        if (deps.startJobRef.get()?.isCompleted == false) return
        if (!deps.starting.compareAndSet(false, true) && deps.shutdownJobRef.get()?.isCompleted != false) return
        PersistentLoggers.info(TAG, "startVpn entry")
        val job = deps.scope.launch(start = CoroutineStart.LAZY) {
            val previousShutdown = deps.shutdownJobRef.get()
            if (previousShutdown != null) {
                val finished = withTimeoutOrNull(deps.shutdownJoinTimeoutMs) { previousShutdown.join() }
                if (finished == null) {
                    // No timeout can transfer resource ownership. Keep waiting cancellably;
                    // a later STOP can still cancel this request and onDestroy can join the owner.
                    PersistentLoggers.warn(TAG, "startVpn: previous shutdown is still running")
                    previousShutdown.join()
                }
                if (previousShutdown.isCancelled) {
                    PersistentLoggers.warn(TAG, "startVpn: previous shutdown was cancelled")
                    deps.onShutdownCancelled()
                    return@launch
                }
                if (!deps.shutdownJobRef.compareAndSet(previousShutdown, null)) return@launch
            }
            ensureActive()
            if (deps.stopping.get()) return@launch
            if (!deps.acquireRuntime()) return@launch
            ensureActive()
            deps.stopSignal.set(false)
            deps.runtimeConfigRestartCancelled.set(false)
            val externalVpnActive = deps.logActiveExternalVpn()
            deps.closeStaleTun()
            deps.onKillswitchReleased()
            deps.loadTunnelLibrary()
            PersistentLoggers.debug(TAG, "loadOnce done libraryLoaded=${deps.isTunnelLibraryLoaded()}")
            if (externalVpnActive) delay(deps.externalVpnReleaseDelayMs)
            ensureActive()
            if (!deps.stopping.get()) deps.startSequence(explicit)
        }
        // Publish ownership before a direct dispatcher can execute/finish or STOP can cancel.
        latestStart = job
        deps.startJobRef.set(job)
        job.invokeOnCompletion { releaseStart(job) }
        job.start()
    }

    @Synchronized
    private fun releaseStart(job: Job) {
        if (latestStart !== job) return
        latestStart = null
        deps.starting.set(false)
        deps.runtimeConfigRestartInProgress.set(false)
    }

    data class Dependencies(
        val scope: CoroutineScope,
        val startJobRef: AtomicReference<Job?>,
        val shutdownJobRef: AtomicReference<Job?>,
        val starting: AtomicBoolean,
        val stopping: AtomicBoolean,
        val stopSignal: AtomicBoolean,
        val runtimeConfigRestartCancelled: AtomicBoolean,
        val runtimeConfigRestartInProgress: AtomicBoolean,
        val shutdownJoinTimeoutMs: Long,
        val externalVpnReleaseDelayMs: Long,
        val closeStaleTun: () -> Unit,
        val onKillswitchReleased: () -> Unit,
        val logActiveExternalVpn: () -> Boolean,
        val loadTunnelLibrary: () -> Unit,
        val isTunnelLibraryLoaded: () -> Boolean,
        val startSequence: suspend (Boolean) -> Unit,
        val acquireRuntime: suspend () -> Boolean = { true },
        val onShutdownCancelled: () -> Unit = {},
    )

    private companion object {
        const val TAG = "OzeroVpnService"
    }
}
