package ru.ozero.desktop.vpn.linux

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Coordinates cancellation with the session owner's lease and startup state. */
internal class LinuxHelperBrokerStartCancellation(
    private val stateLock: Any,
    private val leases: ConcurrentHashMap<String, LinuxHelperBrokerLeaseState>,
    private val failure: AtomicReference<Throwable?>,
    private val readyReceived: () -> Boolean,
    private val terminateUnready: () -> Unit,
    private val completeBrokerFailure: (LinuxHelperBrokerException) -> Unit,
    private val stop: (String, Long) -> Unit,
) {
    private data class PendingStartCancellation(
        val accepted: Boolean = false,
        val leasesToStop: List<String> = emptyList(),
        val startupFailure: LinuxHelperBrokerException? = null,
    )

    fun cancel(modes: Set<String>, timeoutMillis: Long): Boolean {
        val cancellation = markPendingStartsCancelled(modes, timeoutMillis)
        if (!cancellation.accepted) return false
        finishPendingStartCancellation(cancellation, timeoutMillis)
        return true
    }

    fun cancelAsync(modes: Set<String>, timeoutMillis: Long): Boolean {
        val cancellation = markPendingStartsCancelled(modes, timeoutMillis)
        return finishPendingStartCancellationAsync(cancellation, timeoutMillis)
    }

    fun cancelOwnerAsync(owner: AtomicBoolean, timeoutMillis: Long): Boolean {
        require(timeoutMillis > 0)
        val cancellation = markPendingStartsCancelled(timeoutMillis) { it.cancelRequested === owner }
        return finishPendingStartCancellationAsync(cancellation, timeoutMillis)
    }

    private fun finishPendingStartCancellationAsync(
        cancellation: PendingStartCancellation,
        timeoutMillis: Long,
    ): Boolean {
        if (!cancellation.accepted) return false
        if (cancellation.startupFailure == null && cancellation.leasesToStop.isEmpty()) return true
        Thread(
            { finishPendingStartCancellation(cancellation, timeoutMillis) },
            "ozero-linux-helper-broker-cancel",
        ).apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun markPendingStartsCancelled(modes: Set<String>, timeoutMillis: Long): PendingStartCancellation {
        require(modes.isNotEmpty())
        return markPendingStartsCancelled(timeoutMillis) { it.mode in modes }
    }

    private fun markPendingStartsCancelled(
        timeoutMillis: Long,
        matches: (LinuxHelperBrokerLeaseState) -> Boolean,
    ): PendingStartCancellation {
        require(timeoutMillis > 0)
        var signalsToComplete: List<LinuxHelperBrokerLeaseState> = emptyList()
        val cancellation = synchronized(stateLock) {
            val candidates = leases.entries.filter { (_, state) ->
                state.startPending && matches(state) && !state.stopped && state.cancellationFailure == null
            }
            if (candidates.isEmpty()) return PendingStartCancellation()

            val cancelledBeforeRequest = mutableListOf<LinuxHelperBrokerLeaseState>()
            val leasesToStop = mutableListOf<String>()
            candidates.forEach { (leaseId, state) ->
                if (state.startRequestSent) {
                    leasesToStop += leaseId
                } else {
                    state.cancellationFailure = cancelledBeforeAuthorization()
                    cancelledBeforeRequest += state
                }
            }

            val anotherUncancelledStartIsWaiting = leases.values.any { state ->
                state.startPending && !state.startRequestSent && !state.stopped && state.cancellationFailure == null
            }
            val shouldAbortStartup =
                !readyReceived() &&
                    cancelledBeforeRequest.isNotEmpty() &&
                    !anotherUncancelledStartIsWaiting
            val startupFailure = if (shouldAbortStartup) {
                val original = requireNotNull(cancelledBeforeRequest.first().cancellationFailure)
                LinuxHelperBrokerException(
                    original.message ?: "Linux helper start was cancelled before authorization",
                    original.cause,
                    helperDidNotRun = true,
                    discardBroker = true,
                ).also { failure -> cancelledBeforeRequest.forEach { it.cancellationFailure = failure } }
            } else {
                null
            }
            val claimedStartupFailure = startupFailure?.takeIf { failure.compareAndSet(null, it) }
            if (claimedStartupFailure == null) signalsToComplete = cancelledBeforeRequest
            PendingStartCancellation(
                accepted = true,
                leasesToStop = leasesToStop,
                startupFailure = claimedStartupFailure,
            )
        }
        signalsToComplete.forEach { state ->
            state.cancellationFailure?.let { state.cancelledBeforeRequest.completeExceptionally(it) }
        }
        return cancellation
    }

    private fun finishPendingStartCancellation(cancellation: PendingStartCancellation, timeoutMillis: Long) {
        cancellation.startupFailure?.let { startupFailure ->
            try {
                terminateUnready()
            } finally {
                completeBrokerFailure(startupFailure)
            }
        }
        cancellation.leasesToStop.forEach { leaseId -> runCatching { stop(leaseId, timeoutMillis) } }
    }
}
