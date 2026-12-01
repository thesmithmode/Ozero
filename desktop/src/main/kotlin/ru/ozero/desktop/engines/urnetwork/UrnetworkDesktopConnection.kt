package ru.ozero.desktop.engines.urnetwork

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

internal class UrnetworkDesktopConnection(
    private val hostAdapter: UrnetworkDesktopHostAdapter,
) {
    enum class State { STOPPED, STARTING, CONNECTED, STOPPING, FAILED }

    data class Snapshot(val state: State, val failure: String?)

    private val state = AtomicReference(State.STOPPED)
    @Volatile private var session: UrnetworkDesktopSdkSession? = null
    @Volatile private var egressTarget: UrnetworkDesktopEgressTarget? = null
    @Volatile private var failureMessage: String? = null
    @Volatile private var pendingStartupCleanup: AutoCloseable? = null

    @Synchronized
    fun connect(termsAccepted: Boolean) {
        check(session == null && egressTarget == null && pendingStartupCleanup == null) {
            "URnetwork cleanup must complete before another start"
        }
        check(state.compareAndSet(State.STOPPED, State.STARTING) || state.compareAndSet(State.FAILED, State.STARTING)) {
            "URnetwork is already starting or connected"
        }
        failureMessage = null
        try {
            session = hostAdapter.start(termsAccepted)
            state.set(State.CONNECTED)
        } catch (failure: Throwable) {
            pendingStartupCleanup = (failure as? UrnetworkStartupCleanupException)?.pendingCleanup
            failureMessage = failure.message ?: "URnetwork could not connect"
            state.set(State.FAILED)
            throw failure
        }
    }

    @Synchronized
    fun disconnect() {
        val active = session
        val egress = egressTarget
        if (active == null && egress == null && pendingStartupCleanup == null) {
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
            state.set(State.STOPPED)
        } catch (failure: Throwable) {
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
        return Snapshot(targetState, failureMessage)
    }

    @Synchronized
    fun prepareEgressTarget(termsAccepted: Boolean): UrnetworkDesktopEgressTarget {
        check(session == null && egressTarget == null && pendingStartupCleanup == null) {
            "URnetwork full-tunnel session must stop before preparing an egress target"
        }
        return hostAdapter.prepareEgressTarget(termsAccepted).also { egressTarget = it }
    }

    fun startupCleanupComplete() = pendingStartupCleanup == null

    fun exitSignal(): CompletableFuture<Throwable>? = egressTarget?.exitSignal() ?: session?.exitSignal()

    fun stopAndClose(): Boolean = runCatching { disconnect(); true }.getOrDefault(false)
}
