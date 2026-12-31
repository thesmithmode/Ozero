package ru.ozero.enginescore

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One in-flight notification and at most one pending refresh per owner. */
class NetworkChangeBatch(
    scope: CoroutineScope,
    refresh: suspend () -> Unit,
) : AutoCloseable {
    private val pending = Channel<Unit>(Channel.CONFLATED)
    private val worker = scope.launch {
        while (pending.receiveCatching().isSuccess) {
            awaitQuietPeriod()
            ensureActive()
            try {
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed network refresh must not permanently stop later change notifications.
            }
        }
    }

    // Android link/default callbacks and desktop wake signals may arrive in separate turns.
    // Only the signal is queued. The owner resolves the current route when the batch runs.
    private suspend fun awaitQuietPeriod() {
        withTimeoutOrNull(MAX_WAIT_MS) {
            while (withTimeoutOrNull(QUIET_MS) { pending.receive() } != null) {
                ensureActive()
            }
        }
    }

    fun offer(): Boolean = worker.isActive && pending.trySend(Unit).isSuccess

    override fun close() {
        pending.cancel()
        worker.cancel()
    }

    private companion object {
        const val QUIET_MS = 150L
        const val MAX_WAIT_MS = 600L
    }
}
