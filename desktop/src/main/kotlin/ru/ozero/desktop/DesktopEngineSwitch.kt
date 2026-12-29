package ru.ozero.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.desktop.engines.singbox.ProtectedAutoStart
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class DesktopEngineSwitch(
    private val timeoutMillis: Long = 30_000,
    private val pollMillis: Long = 50,
) {
    class Session(
        val readState: () -> State,
        val cancelStart: () -> Unit,
        val stop: suspend () -> Unit,
    ) {
        var cancelCleanup: suspend () -> Boolean = { true }
    }

    private val lock = Any()

    enum class ConnectionLifecycleState { IDLE, STOPPING, STARTING, VERIFYING, CONNECTED, CANCELLED, FAILED }

    /** Each reservation is a unique attempt identity, even on a retry of the same engine. */
    class Cancellation internal constructor(val engineId: String) {
        internal var protectedAutoStart: ProtectedAutoStart? = null
        internal var singboxCandidateOrder: ru.ozero.desktop.engines.singbox.DesktopSingboxCandidateOrder? = null
        private val callbackLock = Any()
        private var cancelCallback: (() -> Unit)? = null

        @Volatile
        var state = ConnectionLifecycleState.IDLE
            private set

        val isCancelled: Boolean get() = state == ConnectionLifecycleState.CANCELLED

        /** Cancellation alone says nothing about resources retained by this specific start. */
        @Volatile
        internal var cancelledStartupCleaned = false
            private set

        internal fun confirmCancelledStartupCleanup() {
            cancelledStartupCleaned = true
        }

        internal val isStarting: Boolean
            get() = when (state) {
                ConnectionLifecycleState.STARTING, ConnectionLifecycleState.VERIFYING,
                ConnectionLifecycleState.CONNECTED -> true
                else -> false
            }

        private val canAdvance: Boolean
            get() = !isCancelled &&
                state != ConnectionLifecycleState.CONNECTED &&
                state != ConnectionLifecycleState.FAILED

        internal fun beginStopping() = advance(ConnectionLifecycleState.IDLE, ConnectionLifecycleState.STOPPING)
        internal fun beginStart() = advance(ConnectionLifecycleState.STOPPING, ConnectionLifecycleState.STARTING)
        internal fun beginVerification() =
            advance(ConnectionLifecycleState.STARTING, ConnectionLifecycleState.VERIFYING)

        private fun advance(expected: ConnectionLifecycleState, next: ConnectionLifecycleState): Boolean =
            synchronized(callbackLock) {
                if (state != expected) return false
                state = next
                true
            }

        internal fun cancel(): Boolean = synchronized(callbackLock) {
            if (!canAdvance) return false
            state = ConnectionLifecycleState.CANCELLED
            val callback = cancelCallback
            cancelCallback = null
            callback?.invoke()
            true
        }

        internal fun commit(): Boolean = synchronized(callbackLock) {
            if (!canAdvance || state == ConnectionLifecycleState.STOPPING) return false
            state = ConnectionLifecycleState.CONNECTED
            cancelCallback = null
            true
        }

        internal fun fail() = synchronized(callbackLock) {
            if (canAdvance) state = ConnectionLifecycleState.FAILED
            cancelCallback = null
        }

        internal fun onCancel(callback: () -> Unit): Boolean = synchronized(callbackLock) {
            if (!canAdvance) return false
            cancelCallback = callback
            true
        }

        internal fun clearCancelCallback() = synchronized(callbackLock) { cancelCallback = null }

        internal fun <T> whileActive(action: () -> T): T? = synchronized(callbackLock) {
            if (canAdvance) action() else null
        }
    }

    /** The owner advances only when a retry is admitted under the switch lock. */
    class RetryGuard internal constructor(
        internal var owner: Cancellation?,
        internal val activeSessions: Set<Session>,
    )

    private val cancellations = mutableMapOf<String, Cancellation>()
    private var active: Cancellation? = null
    private var pending: Cancellation? = null
    private var latestAdmittedOwner: Cancellation? = null
    private var idleProbeOwner: Any? = null

    /** Swing may deliver completed feedback after a newer switch has already finished. */
    fun ifLatestAttempt(owner: Cancellation, publish: () -> Unit): Unit = synchronized(lock) {
        if (latestAdmittedOwner === owner && !owner.isCancelled) publish()
    }

    fun isLatestAttempt(owner: Cancellation): Boolean = synchronized(lock) {
        latestAdmittedOwner === owner && !owner.isCancelled
    }

    fun retryGuard(owner: Cancellation?, sessions: List<Session>): RetryGuard =
        RetryGuard(owner, sessions.filter { it.readState().isActiveForRetry() }.toSet())

    private fun hasNewActiveSession(sessions: List<Session>, guard: RetryGuard?): Boolean =
        sessions.any { it.readState().isActiveForRetry() && (guard == null || it !in guard.activeSessions) }

    fun registerCancellation(engineId: String): Cancellation? = synchronized(lock) {
        if (idleProbeOwner != null || engineId in cancellations) {
            null
        } else {
            Cancellation(engineId).also { cancellations[engineId] = it }
        }
    }

    /** Probe and VPN-start reservations compete under the same lock, before either performs I/O. */
    fun reserveIdleProbe(): AutoCloseable? = synchronized(lock) {
        val switching = cancellations.isNotEmpty() || active != null || pending != null
        if (idleProbeOwner != null || switching) {
            return@synchronized null
        }
        val owner = Any()
        idleProbeOwner = owner
        AutoCloseable { synchronized(lock) { if (idleProbeOwner === owner) idleProbeOwner = null } }
    }

    fun cancelAttempt(engineId: String): Boolean? = synchronized(lock) { cancellations[engineId]?.cancel() }

    internal fun isCurrentAttemptCancelled(engineId: String): Boolean = synchronized(lock) {
        cancellations[engineId]?.isCancelled == true
    }

    /** Cancel only this caller's attempt, never its predecessor or a queued or replacement start. */
    fun cancelAttempt(owner: Cancellation, cancelRunningOwner: () -> Unit): Boolean = synchronized(lock) {
        if (cancellations[owner.engineId] !== owner) return false
        val running = active === owner && owner.isStarting
        if (!owner.cancel()) return false
        if (running) cancelRunningOwner()
        true
    }

    fun releaseCancellation(cancellation: Cancellation) = synchronized(lock) {
        if (cancellations[cancellation.engineId] === cancellation) cancellations.remove(cancellation.engineId)
        Unit
    }

    fun cancelDuringCleanup(): Boolean = synchronized(lock) {
        val attempt = pending ?: active ?: return false
        attempt.state == ConnectionLifecycleState.STOPPING && attempt.cancel()
    }

    suspend fun connect(
        engineId: String,
        sessions: List<Session>,
        owner: Cancellation? = null,
        allowReplacement: Boolean = true,
        retryGuard: RetryGuard? = null,
        start: suspend () -> DesktopEngineStartOutcome,
    ): DesktopEngineStartOutcome {
        val attempt = owner ?: Cancellation(engineId)
        val admission = admit(engineId, owner, attempt, allowReplacement, retryGuard)
        admission.failure?.let { return it }
        return try {
            if (!allowReplacement && hasNewActiveSession(sessions, retryGuard)) {
                return DesktopEngineStartOutcome.Rejected
            }
            val result = cleanupAndStart(attempt, admission.predecessor, sessions, start)
            if ((attempt.isCancelled || result != DesktopEngineStartOutcome.Started) &&
                !cleanupCancelledSessions(sessions)
            ) {
                DesktopEngineStartOutcome.Failed(false, "Не удалось очистить отменённое подключение.")
            } else {
                result
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { cleanupCancelledSessions(sessions) }
            throw cancelled
        } finally {
            synchronized(lock) {
                if (active === attempt) active = null
                if (pending === attempt) pending = null
            }
        }
    }

    private class Admission(
        val predecessor: Cancellation? = null,
        val failure: DesktopEngineStartOutcome? = null,
    )

    private fun admit(
        engineId: String,
        owner: Cancellation?,
        attempt: Cancellation,
        allowReplacement: Boolean,
        retryGuard: RetryGuard?,
    ): Admission = synchronized(lock) {
        if (idleProbeOwner != null || (retryGuard != null && retryGuard.owner !== latestAdmittedOwner)) {
            return@synchronized Admission(failure = DesktopEngineStartOutcome.Rejected)
        }
        if (owner != null && (owner.isCancelled || cancellations[engineId] !== owner)) {
            return@synchronized Admission(failure = DesktopEngineStartOutcome.Cancelled)
        }
        val existing = active
        if (pending != null || existing?.engineId == engineId) {
            return@synchronized Admission(failure = DesktopEngineStartOutcome.Rejected)
        }
        if (existing != null && (!allowReplacement || !existing.isStarting)) {
            return@synchronized Admission(failure = DesktopEngineStartOutcome.Rejected)
        }
        if (!attempt.beginStopping()) return@synchronized Admission(failure = DesktopEngineStartOutcome.Cancelled)
        if (existing == null) active = attempt else pending = attempt
        latestAdmittedOwner = attempt
        if (retryGuard != null) retryGuard.owner = attempt
        Admission(predecessor = existing)
    }

    private suspend fun cleanupAndStart(
        attempt: Cancellation,
        predecessor: Cancellation?,
        sessions: List<Session>,
        start: suspend () -> DesktopEngineStartOutcome,
    ): DesktopEngineStartOutcome {
        val stopped = withTimeoutOrNull(timeoutMillis) {
            if (predecessor != null) waitForPreviousStart(attempt, predecessor, sessions)
            sessions.all { session ->
                if (attempt.isCancelled) return@all true
                when (stop(session, attempt)) {
                    State.STOPPED -> true
                    // Cancelling the switch may leave the original live connection in place.
                    State.VERIFIED, State.ACTIVE_UNVERIFIED -> attempt.isCancelled
                    else -> false
                }
            }
        }
        return when {
            stopped == null -> DesktopEngineStartOutcome.Failed(
                false,
                "Прежний VPN-сеанс не успел отключиться. Дождитесь отключения и повторите подключение.",
            )
            !stopped -> DesktopEngineStartOutcome.Failed(
                false,
                "Не удалось отключить прежний VPN-сеанс. Повторите отключение.",
            )
            !attempt.beginStart() -> DesktopEngineStartOutcome.Cancelled
            else -> start()
        }.also { result ->
            if (result is DesktopEngineStartOutcome.Failed) attempt.fail()
        }
    }

    private suspend fun cleanupCancelledSessions(sessions: List<Session>): Boolean =
        sessions.map { it.cancelCleanup() }.all { it }

    suspend fun disconnectSessions(sessions: List<Session>): Boolean =
        withTimeoutOrNull(timeoutMillis) { sessions.all { stop(it) == State.STOPPED } } ?: false

    private suspend fun waitForPreviousStart(
        attempt: Cancellation,
        predecessor: Cancellation,
        sessions: List<Session>,
    ) {
        while (true) {
            synchronized(lock) {
                if (attempt.isCancelled) return
                if (active !== predecessor) {
                    pending = null
                    active = attempt
                    return
                }
            }
            sessions.filter { it.readState() == State.STARTING }.forEach { it.cancelStart() }
            delay(pollMillis)
        }
    }

    private suspend fun stop(session: Session, attempt: Cancellation? = null): State {
        if (session.readState() == State.STARTING) session.cancelStart()
        val settled = awaitStableState(session)
        if (settled == State.STOPPED || attempt?.isCancelled == true) return settled
        session.stop()
        return awaitStableState(session)
    }

    private suspend fun awaitStableState(session: Session): State {
        var state = session.readState()
        while (state == State.STARTING || state == State.STOPPING) {
            delay(pollMillis)
            state = session.readState()
        }
        return state
    }
}

private fun State.isActiveForRetry(): Boolean = this != State.STOPPED && this != State.FAILED
