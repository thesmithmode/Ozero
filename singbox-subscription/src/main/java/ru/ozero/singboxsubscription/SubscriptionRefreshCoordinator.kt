package ru.ozero.singboxsubscription

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import ru.ozero.singboxroom.entity.SubscriptionGroup

internal class SubscriptionRefreshCoordinator {
    private data class Source(
        val id: Long,
        val url: String,
        val builtin: Boolean,
        val insecureTls: Boolean,
        val connectedOnly: Boolean,
    )
    internal data class Outcome(val result: Result<Int>, val source: SubscriptionGroup?)
    private class Flight(val source: Source, val scheduled: Boolean, val insecureRetry: Boolean) {
        val done = CompletableDeferred<Outcome>()
    }

    private class Group {
        var latest: Flight? = null
        var participants = 0
    }

    private val groups = mutableMapOf<Long, Group>()

    suspend fun refresh(
        requested: SubscriptionGroup,
        scheduled: Boolean,
        insecureRetry: Boolean,
        current: suspend () -> SubscriptionGroup?,
        action: suspend (SubscriptionGroup, Boolean) -> Outcome,
    ): Result<Int> {
        val group = synchronized(groups) {
            groups.getOrPut(requested.id) { Group() }.also { it.participants++ }
        }
        try {
            return group.refresh(requested, scheduled, insecureRetry, current, action)
        } finally {
            synchronized(groups) {
                group.participants--
                if (group.participants == 0) groups.remove(requested.id)
            }
        }
    }

    private suspend fun Group.refresh(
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
            val flight = synchronized(this) {
                latest?.takeUnless { it.done.isCompleted } ?: candidate.also { latest = it }
            }
            if (flight === candidate) {
                try {
                    val outcome = action(requested, waited)
                    flight.done.complete(outcome)
                    return outcome.result
                } catch (failure: Throwable) {
                    flight.done.completeExceptionally(failure)
                    throw failure
                }
            }
            val outcome = flight.awaitOutcome()
            // Reading the current source can suspend while a later refresh starts and finishes.
            if (
                outcome != null &&
                canShare(flight, outcome, source, scheduled, insecureRetry, current) &&
                synchronized(this) { latest === flight }
            ) {
                return outcome.result
            }
            waited = true
        }
    }

    private suspend fun Flight.awaitOutcome(): Outcome? =
        try {
            done.await()
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
            null
        }

    private suspend fun canShare(
        flight: Flight,
        outcome: Outcome,
        source: Source,
        scheduled: Boolean,
        insecureRetry: Boolean,
        current: suspend () -> SubscriptionGroup?,
    ): Boolean {
        if (scheduled == flight.scheduled || insecureRetry || flight.insecureRetry) return false
        if (source != flight.source || outcome.source?.source() != source) return false
        return current()?.source() == source
    }

    private fun SubscriptionGroup.source() =
        Source(id, subscriptionUrl, isBuiltin, allowInsecureTls, updateWhenConnectedOnly)
}
