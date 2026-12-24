package ru.ozero.desktop

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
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
    )

    private class Attempt(val engineId: String, val owner: Cancellation?) {
        var starting = false
        var cancelled = false
        var finished = false
    }

    private val lock = Any()
    class Cancellation internal constructor(val engineId: String) {
        private val state = AtomicInteger(OPEN)
        private val callbackLock = Any()
        private var cancelCallback: (() -> Unit)? = null
        val isCancelled: Boolean get() = state.get() == CANCELLED

        internal fun cancel(): Boolean = synchronized(callbackLock) {
            if (!state.compareAndSet(OPEN, CANCELLED)) return false
            cancelCallback?.invoke()
            cancelCallback = null
            true
        }

        internal fun commit(): Boolean = synchronized(callbackLock) { state.compareAndSet(OPEN, COMMITTED) }

        internal fun onCancel(callback: () -> Unit): Boolean = synchronized(callbackLock) {
            if (state.get() != OPEN) return false
            cancelCallback = callback
            true
        }

        internal fun clearCancelCallback() = synchronized(callbackLock) { cancelCallback = null }

        internal fun <T> whileActive(action: () -> T): T? = synchronized(callbackLock) {
            if (state.get() == OPEN) action() else null
        }

        private companion object {
            const val OPEN = 0
            const val CANCELLED = 1
            const val COMMITTED = 2
        }
    }

    private val cancellations = mutableMapOf<String, Cancellation>()
    private var active: Attempt? = null
    private var pending: Attempt? = null
    private var latestAdmittedOwner: Cancellation? = null
    private var idleProbeOwner: Any? = null

    /** Swing may deliver completed feedback after a newer switch has already finished. */
    fun ifLatestAttempt(owner: Cancellation, publish: () -> Unit): Unit = synchronized(lock) {
        if (latestAdmittedOwner === owner && !owner.isCancelled) publish()
    }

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

    /** Cancel only this caller's attempt, never its predecessor or a queued or replacement start. */
    fun cancelAttempt(owner: Cancellation, cancelRunningOwner: () -> Unit): Boolean = synchronized(lock) {
        if (cancellations[owner.engineId] !== owner || !owner.cancel()) return false
        val attempt = active?.takeIf { it.owner === owner } ?: pending?.takeIf { it.owner === owner }
        if (attempt != null) {
            if (attempt.starting) cancelRunningOwner() else attempt.cancelled = true
        }
        true
    }

    fun releaseCancellation(cancellation: Cancellation) = synchronized(lock) {
        if (cancellations[cancellation.engineId] === cancellation) cancellations.remove(cancellation.engineId)
        Unit
    }

    fun cancelDuringCleanup(): Boolean = synchronized(lock) {
        val attempt = pending ?: active?.takeUnless { it.starting } ?: return false
        if (attempt.cancelled) return false
        attempt.cancelled = true
        true
    }

    suspend fun connect(
        engineId: String,
        sessions: List<Session>,
        owner: Cancellation? = null,
        start: suspend () -> DesktopEngineStartOutcome,
    ): DesktopEngineStartOutcome {
        val attempt = Attempt(engineId, owner)
        val predecessor = synchronized(lock) {
            if (idleProbeOwner != null) return DesktopEngineStartOutcome.Rejected
            if (owner != null && (owner.isCancelled || cancellations[engineId] !== owner)) {
                return DesktopEngineStartOutcome.Cancelled
            }
            val existing = active
            if (pending != null || existing?.engineId == engineId) return DesktopEngineStartOutcome.Rejected
            if (existing == null) {
                active = attempt
            } else if (existing.starting) {
                pending = attempt
            } else {
                return DesktopEngineStartOutcome.Rejected
            }
            latestAdmittedOwner = owner
            existing
        }
        return try {
            val stopped = withTimeoutOrNull(timeoutMillis) {
                if (predecessor != null) {
                    waitForPreviousStart(attempt, predecessor, sessions)
                }
                sessions.all { session ->
                    if (isCancelled(attempt)) return@all true
                    when (stop(session)) {
                        State.STOPPED -> true
                        // Cancelling the switch may leave the original live connection in place.
                        State.VERIFIED, State.ACTIVE_UNVERIFIED -> isCancelled(attempt)
                        // Never report an explicit cleanup failure as ordinary cancellation.
                        else -> false
                    }
                }
            }
            when {
                stopped == null -> DesktopEngineStartOutcome.Failed(
                    false,
                    "Прежний VPN-сеанс не успел отключиться. Дождитесь отключения и повторите подключение.",
                )

                !stopped -> DesktopEngineStartOutcome.Failed(
                    false,
                    "Не удалось отключить прежний VPN-сеанс. Повторите отключение.",
                )

                else -> {
                    val cancelled = synchronized(lock) {
                        attempt.cancelled.also { attempt.starting = !it }
                    }
                    if (cancelled) DesktopEngineStartOutcome.Cancelled else start()
                }
            }
        } finally {
            synchronized(lock) {
                if (active === attempt) active = null
                if (pending === attempt) pending = null
                attempt.finished = true
            }
        }
    }

    suspend fun disconnectSessions(sessions: List<Session>): Boolean =
        withTimeoutOrNull(timeoutMillis) { sessions.all { stop(it) == State.STOPPED } } ?: false

    private fun isCancelled(attempt: Attempt): Boolean = synchronized(lock) { attempt.cancelled }

    private suspend fun waitForPreviousStart(attempt: Attempt, predecessor: Attempt, sessions: List<Session>) {
        while (true) {
            synchronized(lock) {
                if (attempt.cancelled) return
                if (predecessor.finished) {
                    pending = null
                    active = attempt
                    return
                }
            }
            sessions.filter { it.readState() == State.STARTING }.forEach { it.cancelStart() }
            delay(pollMillis)
        }
    }

    private suspend fun stop(session: Session): State {
        if (session.readState() == State.STARTING) session.cancelStart()
        val settled = awaitStableState(session)
        if (settled == State.STOPPED) return settled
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
