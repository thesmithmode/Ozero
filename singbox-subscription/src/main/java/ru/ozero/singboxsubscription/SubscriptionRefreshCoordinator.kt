package ru.ozero.singboxsubscription

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import ru.ozero.singboxroom.entity.SubscriptionGroup

internal class SubscriptionRefreshCoordinator {
    private data class Source(val id: Long, val url: String, val builtin: Boolean, val insecureTls: Boolean)
    internal data class Outcome(val result: Result<Int>, val source: SubscriptionGroup?)
    private class Flight(val source: Source, val scheduled: Boolean, val insecureRetry: Boolean) {
        val done = CompletableDeferred<Outcome>()
    }

    private val flights = mutableMapOf<Long, Flight>()

    suspend fun refresh(
        requested: SubscriptionGroup,
        scheduled: Boolean,
        insecureRetry: Boolean,
        current: suspend () -> SubscriptionGroup?,
        action: suspend (SubscriptionGroup, Boolean) -> Outcome,
    ): Result<Int> {
        var waited = false
        while (true) {
            val source = requested.source()
            val candidate = Flight(source, scheduled, insecureRetry)
            val flight = synchronized(flights) { flights.getOrPut(requested.id) { candidate } }
            if (flight === candidate) {
                try {
                    val outcome = action(requested, waited)
                    synchronized(flights) { flights.remove(requested.id, flight) }
                    flight.done.complete(outcome)
                    return outcome.result
                } catch (failure: Throwable) {
                    synchronized(flights) { flights.remove(requested.id, flight) }
                    flight.done.completeExceptionally(failure)
                    throw failure
                }
            }
            val outcome = try {
                flight.done.await()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            }
            if (outcome != null && scheduled != flight.scheduled && !insecureRetry && !flight.insecureRetry &&
                source == flight.source && outcome.source?.source() == source && current()?.source() == source
            ) {
                return outcome.result
            }
            waited = true
        }
    }

    private fun SubscriptionGroup.source() = Source(id, subscriptionUrl, isBuiltin, allowInsecureTls)
}
