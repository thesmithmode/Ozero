package ru.ozero.enginegfvpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** One in-flight notification and at most one pending refresh per SDK session. */
internal class GfVpnNetworkChanges(
    scope: CoroutineScope,
    refresh: suspend () -> Unit,
) : AutoCloseable {
    private val pending = Channel<Unit>(Channel.CONFLATED)
    private val worker = scope.launch {
        while (pending.receiveCatching().isSuccess) {
            try {
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed network refresh must not permanently stop later change notifications.
            }
        }
    }

    fun offer(): Boolean = pending.trySend(Unit).isSuccess

    override fun close() {
        pending.cancel()
        worker.cancel()
    }
}
