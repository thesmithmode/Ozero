package ru.ozero.desktop.engines.urnetwork

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicReference
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging

internal fun safeUrnetworkJournalFailure(failure: Throwable): Throwable {
    val message = when (failure.message) {
        "URnetwork packet path failed" -> "URnetwork packet path failed"
        "URnetwork provide mode failed" -> "URnetwork provide mode failed"
        "URnetwork session monitor failed" -> "URnetwork session monitor failed"
        "URnetwork connection ended unexpectedly" -> "URnetwork connection ended unexpectedly"
        "URnetwork egress target cleanup is incomplete" -> "URnetwork egress target cleanup is incomplete"
        "URnetwork session cleanup failed" -> "URnetwork session cleanup failed"
        else -> safeUrnetworkAuthMessage(failure.message) ?: "URnetwork connection failed"
    }
    return IOException(message).also { safe ->
        if (failure.suppressed.any { it.message == "URnetwork provide mode failed" }) {
            safe.addSuppressed(IOException("URnetwork provide mode failed"))
        }
    }
}

internal class UrnetworkDesktopConnection(
    private val hostAdapter: UrnetworkDesktopHostAdapter,
    private val prepareTarget: (Boolean) -> UrnetworkDesktopEgressTarget = { ipv6 ->
        hostAdapter.prepareEgressTarget(ipv6)
    },
    private val startSession: () -> UrnetworkDesktopRuntimeSession = hostAdapter::start,
) {
    enum class State { STOPPED, STARTING, CONNECTED, VERIFIED, STOPPING, FAILED }
    enum class ConnectResult { CONNECTED, CANCELLED }

    data class Snapshot(
        val state: State,
        val failure: String?,
        val diagnosticFailure: Throwable? = null,
        val cleanupPending: Boolean = false,
    )

    private val state = AtomicReference(State.STOPPED)
    private val startupLock = Any()

    @Volatile private var session: UrnetworkDesktopRuntimeSession? = null

    @Volatile private var egressTarget: UrnetworkDesktopEgressTarget? = null

    @Volatile private var failureMessage: String? = null

    @Volatile private var diagnosticFailure: Throwable? = null

    @Volatile private var verified = false

    @Volatile private var cancelConnectRequested = false

    @Volatile private var pendingStartupCleanup: AutoCloseable? = null

    @Volatile private var startupThread: Thread? = null
    private var startupCompletion: CompletableFuture<Unit>? = null
    private var startupCleanupInProgress = false

    @Synchronized
    fun connect(): ConnectResult {
        val completion = CompletableFuture<Unit>()
        check(session == null && egressTarget == null && pendingStartupCleanup == null) {
            "URnetwork cleanup must complete before another start"
        }
        beginStartup(completion)
        failureMessage = null
        diagnosticFailure = null
        verified = false
        try {
            val started = startSession()
            if (!cancelConnectRequested) validateStartedSession(started)
            val cancelled = synchronized(startupLock) {
                if (!cancelConnectRequested) {
                    session = started
                    state.set(State.CONNECTED)
                    startupThread = null
                }
                cancelConnectRequested
            }
            if (cancelled) {
                try {
                    cleanupAfterCancellation { started.close() }
                    state.set(State.STOPPED)
                    return ConnectResult.CANCELLED
                } catch (cleanupFailure: Throwable) {
                    session = started
                    diagnosticFailure = cleanupFailure
                    failureMessage = cleanupFailure.message ?: "URnetwork cancellation cleanup failed"
                    state.set(State.FAILED)
                    throw cleanupFailure
                }
            }
            return ConnectResult.CONNECTED
        } catch (failure: Throwable) {
            val retainedCleanup = (failure as? UrnetworkStartupCleanupException)?.pendingCleanup
            if (cancelConnectRequested && retainedCleanup == null && session == null) {
                failureMessage = null
                diagnosticFailure = null
                state.set(State.STOPPED)
                return ConnectResult.CANCELLED
            }
            diagnosticFailure = failure
            pendingStartupCleanup = retainedCleanup
            failureMessage = failure.message ?: "URnetwork could not connect"
            state.set(State.FAILED)
            throw failure
        } finally {
            synchronized(startupLock) {
                if (startupThread === Thread.currentThread()) startupThread = null
                completion.complete(Unit)
            }
        }
    }

    private fun validateStartedSession(started: UrnetworkDesktopRuntimeSession) {
        try {
            check(started.isReady()) { "URnetwork packet bridge is not ready" }
        } catch (failure: Throwable) {
            runCatching { cleanupAfterCancellation { started.close() } }
                .onFailure { cleanupFailure ->
                    session = started
                    if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                }
            throw failure
        }
    }

    private inline fun cleanupAfterCancellation(cleanup: () -> Unit) {
        val interrupted = synchronized(startupLock) {
            startupCleanupInProgress = true
            Thread.interrupted()
        }
        try {
            cleanup()
        } finally {
            synchronized(startupLock) { startupCleanupInProgress = false }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    fun cancelConnect(): Boolean = synchronized(startupLock) {
        if (state.get() != State.STARTING) return@synchronized false
        if (!cancelConnectRequested) {
            cancelConnectRequested = true
            if (!startupCleanupInProgress) {
                startupThread?.takeUnless { it === Thread.currentThread() }?.interrupt()
            }
        }
        true
    }

    fun disconnect() {
        // connect() owns this monitor during startup. Request cancellation before waiting for it.
        val cancelled = cancelStarting() ?: synchronized(this) {
            cancelStarting().also { if (it == null) disconnectLocked() }
        }
        // A callback on the startup thread cannot wait for itself.
        if (cancelled != null && cancelled.first !== Thread.currentThread()) {
            cancelled.second.join()
            synchronized(this) {
                val sameStartup = synchronized(startupLock) { startupCompletion === cancelled.second }
                if (sameStartup && state.get() == State.FAILED) disconnectLocked()
            }
        }
    }

    private fun cancelStarting(): Pair<Thread, CompletableFuture<Unit>>? =
        synchronized(startupLock) {
            val owner = startupThread
            if (owner == null || !cancelConnect()) return@synchronized null
            owner to checkNotNull(startupCompletion)
        }

    private fun disconnectLocked() {
        val active = session
        val egress = egressTarget
        if (active == null && egress == null && pendingStartupCleanup == null) {
            verified = false
            failureMessage = null
            diagnosticFailure = null
            state.set(State.STOPPED)
            return
        }
        state.set(State.STOPPING)
        try {
            active?.close()
            session = null
            egress?.close()
            egressTarget = null
            pendingStartupCleanup?.close()
            pendingStartupCleanup = null
            verified = false
            // A successful retry is no longer a failed cleanup in Settings or the transition log.
            failureMessage = null
            diagnosticFailure = null
            state.set(State.STOPPED)
        } catch (failure: Throwable) {
            diagnosticFailure = failure
            failureMessage = failure.message ?: "URnetwork cleanup failed"
            state.set(State.FAILED)
            throw failure
        }
    }

    fun serviceSnapshot(query: String): UrnetworkDesktopServices? {
        val active = session
        if (active != null) {
            val result = active.serviceSnapshot(query)
            return result.takeIf { session === active && state.get() == State.CONNECTED }
        }
        val target = egressTarget ?: return null
        val result = target.serviceSnapshot(query)
        return result.takeIf { egressTarget === target }
    }

    fun snapshot(): Snapshot {
        val egress = egressTarget
        val active = session
        val targetState = snapshotState(egress)
        val exitFailure = when {
            egress != null && targetState == State.FAILED ->
                exitFailure(egress.exitSignal()).takeIf { egressTarget === egress }
            egress == null && active != null && targetState == State.CONNECTED ->
                exitFailure(active.exitSignal()).takeIf { session === active && state.get() == State.CONNECTED }
            else -> null
        }
        val visibleState = when {
            exitFailure != null -> State.FAILED
            verified && targetState == State.CONNECTED -> State.VERIFIED
            else -> targetState
        }
        return Snapshot(
            state = visibleState,
            failure = failureMessage ?: if (exitFailure != null) "URnetwork connection ended unexpectedly" else null,
            diagnosticFailure = diagnosticFailure ?: exitFailure,
            cleanupPending = session != null || egress != null || startupCleanupPending(),
        )
    }

    private fun snapshotState(egress: UrnetworkDesktopEgressTarget?): State = when (egress?.currentState) {
        UrnetworkDesktopEgressTarget.State.PREPARED,
        UrnetworkDesktopEgressTarget.State.STARTING -> State.STARTING
        UrnetworkDesktopEgressTarget.State.READY -> State.CONNECTED
        UrnetworkDesktopEgressTarget.State.FAILED -> State.FAILED
        UrnetworkDesktopEgressTarget.State.STOPPING -> State.STOPPING
        UrnetworkDesktopEgressTarget.State.STOPPED, null -> state.get()
    }

    private fun exitFailure(signal: CompletableFuture<Throwable>): Throwable? = try {
        signal.getNow(null)
    } catch (failure: CompletionException) {
        failure.cause ?: failure
    } catch (failure: CancellationException) {
        failure
    }

    @Synchronized
    fun markVerified(): Boolean {
        if (snapshot().state != State.CONNECTED) return false
        val ready = runCatching { egressTarget?.isReady ?: (session?.isReady() == true) }.getOrDefault(false)
        if (!ready) return false
        verified = true
        return true
    }

    fun prepareEgressTarget(
        ipv6Enabled: Boolean = true,
        policyGroupId: String? = null,
        onAdmission: () -> Unit = {},
    ): UrnetworkDesktopEgressTarget {
        val completion = CompletableFuture<Unit>()
        synchronized(this) {
            check(session == null && egressTarget == null && pendingStartupCleanup == null) {
                "URnetwork full-tunnel session must stop before preparing an egress target"
            }
            beginStartup(completion)
            verified = false
            failureMessage = null
            diagnosticFailure = null
        }
        return try {
            onAdmission()
            prepareTargetAfterAdmission(ipv6Enabled, policyGroupId)
        } finally {
            synchronized(startupLock) {
                if (startupThread === Thread.currentThread()) startupThread = null
                completion.complete(Unit)
            }
        }
    }

    private fun beginStartup(completion: CompletableFuture<Unit>) = synchronized(startupLock) {
        check(startupThread == null) {
            if (cancelConnectRequested) {
                "URnetwork startup cleanup is still pending"
            } else {
                "URnetwork is already starting or connected"
            }
        }
        check(
            state.compareAndSet(State.STOPPED, State.STARTING) ||
                state.compareAndSet(State.FAILED, State.STARTING),
        ) {
            "URnetwork is already starting or connected"
        }
        cancelConnectRequested = false
        startupThread = Thread.currentThread()
        startupCompletion = completion
    }

    private fun prepareTargetAfterAdmission(
        ipv6Enabled: Boolean,
        policyGroupId: String?,
    ): UrnetworkDesktopEgressTarget {
        val target = try {
            if (policyGroupId == null) {
                prepareTarget(ipv6Enabled)
            } else {
                hostAdapter.prepareEgressTarget(ipv6Enabled, policyGroupId)
            }
        } catch (failure: Throwable) {
            synchronized(this) {
                pendingStartupCleanup = (failure as? UrnetworkStartupCleanupException)?.pendingCleanup
                val cancelled = cancelConnectRequested && pendingStartupCleanup == null
                diagnosticFailure = failure.takeUnless { cancelled }
                failureMessage = if (cancelled) null else failure.message ?: "URnetwork egress preparation failed"
                state.set(if (cancelled) State.STOPPED else State.FAILED)
            }
            throw failure
        }
        synchronized(this) {
            val cancelled = synchronized(startupLock) {
                egressTarget = target
                if (!cancelConnectRequested) state.set(State.STOPPED)
                cancelConnectRequested
            }
            if (!cancelled) return target
            try {
                cleanupAfterCancellation { target.close() }
                egressTarget = null
                state.set(State.STOPPED)
            } catch (failure: Throwable) {
                diagnosticFailure = failure
                failureMessage = failure.message ?: "URnetwork cancellation cleanup failed"
                state.set(State.FAILED)
                throw failure
            }
            throw CancellationException("URnetwork egress preparation cancelled")
        }
    }

    private fun startupCleanupPending() = pendingStartupCleanup != null || startupThread != null

    fun startupCleanupComplete() = pendingStartupCleanup == null && startupThread == null

    fun exitSignal(): CompletableFuture<Throwable>? = egressTarget?.exitSignal() ?: session?.exitSignal()

    fun stopAndClose(): Boolean = try {
        disconnect()
        startupCleanupComplete()
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (failure: Throwable) {
        DesktopApplicationExceptionLogging.recordCaught("URnetwork", "Stop URnetwork connection", failure)
        false
    }
}
