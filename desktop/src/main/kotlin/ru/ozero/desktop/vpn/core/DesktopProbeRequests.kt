package ru.ozero.desktop.vpn.core

import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

// Prefer the first service when it is responsive. Start at most one extra request
// if it stalls. Only the caller's policy-approved endpoints enter the queue.
internal suspend fun <T : Any> firstProbeResponse(
    endpoints: List<String>,
    probe: suspend (String) -> T?,
): T? {
    if (endpoints.size < 2) return endpoints.firstOrNull()?.let { probe(it) }
    return coroutineScope {
        val pending = ConcurrentLinkedQueue(endpoints)
        val completed = Channel<Result<T?>>(endpoints.size)
        suspend fun consume() {
            while (true) {
                currentCoroutineContext().ensureActive()
                val endpoint = pending.poll() ?: return
                val result = runCatching { probe(endpoint) }
                // A probe may itself signal cancellation. Deliver that result to the
                // owner instead of leaving it waiting for a missing completion.
                completed.trySend(result)
                if (result.isFailure || result.getOrNull() != null) return
            }
        }
        val primary = launch { consume() }
        val alternate = launch {
            delay(FALLBACK_DELAY_MS)
            consume()
        }
        try {
            repeat(endpoints.size) {
                completed.receive().getOrThrow()?.let { return@coroutineScope it }
            }
            null
        } finally {
            primary.cancel()
            alternate.cancel()
        }
    }
}

private const val FALLBACK_DELAY_MS = 400L
