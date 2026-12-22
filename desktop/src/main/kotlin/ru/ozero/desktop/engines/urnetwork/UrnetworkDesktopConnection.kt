package ru.ozero.desktop.engines.urnetwork

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging

internal class UrnetworkDesktopConnection(
    private val hostAdapter: UrnetworkDesktopHostAdapter,
    private val startSession: (Boolean) -> UrnetworkDesktopRuntimeSession = hostAdapter::start,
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

    @Synchronized
    fun connect(termsAccepted: Boolean): ConnectResult {
        check(session == null && egressTarget == null && pendingStartupCleanup == null) {
            "URnetwork cleanup must complete before another start"
        }
        synchronized(startupLock) {
            check(
                state.compareAndSet(State.STOPPED, State.STARTING) ||
                    state.compareAndSet(State.FAILED, State.STARTING),
            ) {
                "URnetwork is already starting or connected"
            }
            cancelConnectRequested = false
            startupThread = Thread.currentThread()
        }
        failureMessage = null
        diagnosticFailure = null
        verified = false
        try {
            val started = startSession(termsAccepted)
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
                    started.close()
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
            }
        }
    }

    fun cancelConnect(): Boolean = synchronized(startupLock) {
        if (state.get() != State.STARTING) return@synchronized false
        if (!cancelConnectRequested) {
            cancelConnectRequested = true
            startupThread?.interrupt()
        }
        true
    }

    @Synchronized
    fun disconnect() {
        val active = session
        val egress = egressTarget
        if (active == null && egress == null && pendingStartupCleanup == null) {
            verified = false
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
            state.set(State.STOPPED)
        } catch (failure: Throwable) {
            diagnosticFailure = failure
            failureMessage = failure.message ?: "URnetwork cleanup failed"
            state.set(State.FAILED)
            throw failure
        }
    }

    fun snapshot(): Snapshot {
        val egress = egressTarget
        val targetState = when (egress?.currentState) {
            UrnetworkDesktopEgressTarget.State.PREPARED,
            UrnetworkDesktopEgressTarget.State.STARTING -> State.STARTING
            UrnetworkDesktopEgressTarget.State.READY -> State.CONNECTED
            UrnetworkDesktopEgressTarget.State.FAILED -> State.FAILED
            UrnetworkDesktopEgressTarget.State.STOPPING -> State.STOPPING
            UrnetworkDesktopEgressTarget.State.STOPPED, null -> state.get()
        }
        val visibleState = if (verified && targetState == State.CONNECTED) State.VERIFIED else targetState
        return Snapshot(
            state = visibleState,
            failure = failureMessage,
            diagnosticFailure = diagnosticFailure,
            cleanupPending = session != null || egress != null || pendingStartupCleanup != null,
        )
    }

    @Synchronized
    fun markVerified(): Boolean {
        if (snapshot().state != State.CONNECTED) return false
        verified = true
        return true
    }

    @Synchronized
    fun prepareEgressTarget(termsAccepted: Boolean, ipv6Enabled: Boolean = true): UrnetworkDesktopEgressTarget {
        check(session == null && egressTarget == null && pendingStartupCleanup == null) {
            "URnetwork full-tunnel session must stop before preparing an egress target"
        }
        verified = false
        failureMessage = null
        diagnosticFailure = null
        return try {
            hostAdapter.prepareEgressTarget(termsAccepted, ipv6Enabled).also { egressTarget = it }
        } catch (failure: Throwable) {
            pendingStartupCleanup = (failure as? UrnetworkStartupCleanupException)?.pendingCleanup
            diagnosticFailure = failure
            failureMessage = failure.message ?: "URnetwork egress preparation failed"
            state.set(if (pendingStartupCleanup == null) State.STOPPED else State.FAILED)
            throw failure
        }
    }

    fun startupCleanupComplete() = pendingStartupCleanup == null

    fun exitSignal(): CompletableFuture<Throwable>? = egressTarget?.exitSignal() ?: session?.exitSignal()

    fun stopAndClose(): Boolean = try {
        disconnect()
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (failure: Throwable) {
        DesktopApplicationExceptionLogging.recordCaught("URnetwork", "Stop URnetwork connection", failure)
        false
    }
}
