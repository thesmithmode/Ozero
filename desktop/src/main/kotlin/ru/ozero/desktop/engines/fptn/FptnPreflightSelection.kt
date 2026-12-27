package ru.ozero.desktop.engines.fptn

import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Prevents late DNS or startup work from launching after the batch has been retired. */
internal class FptnPreflightGate {
    @Volatile var closed: Boolean = false
        private set

    @Synchronized fun <T> enter(block: () -> T): T {
        if (closed) throw CancellationException("FPTN preflight batch closed")
        return block()
    }

    @Synchronized fun close() { closed = true }
}

internal class FptnCredentialRejected : IllegalStateException("FPTN credentials rejected")

/** Each batch is fenced and retired before another batch or tunnel activation can begin. */
internal fun <S, T : Any> selectFptnPreflight(
    candidates: List<S>,
    automatic: Boolean,
    cancelled: () -> Boolean,
    authenticate: (S, Long, FptnPreflightGate) -> T,
    finishBatch: (T?, FptnPreflightGate) -> Unit,
): T {
    require(candidates.isNotEmpty())
    require(automatic || candidates.size == 1)
    val workers = Executors.newFixedThreadPool(if (automatic) minOf(16, candidates.size) else 1) { task ->
        Thread(task, "ozero-fptn-preflight").apply { isDaemon = true }
    }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (automatic) 25 else 20)
    var lastFailure: Throwable = FptnRetryableEndpointFailure("FPTN authentication timed out")
    try {
        repeat(2) {
            var rejected: FptnCredentialRejected? = null
            for (batch in candidates.chunked(if (automatic) 16 else 1)) {
                if (cancelled()) throw CancellationException("FPTN startup cancelled")
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) throw rejected ?: lastFailure
                val maxSeconds = if (automatic) 10L else 15L
                val timeoutMs = minOf(maxSeconds, (TimeUnit.NANOSECONDS.toMillis(remaining) + 999) / 1000) * 1000
                val batchDeadline = minOf(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs))
                val gate = FptnPreflightGate()
                val results = ExecutorCompletionService<T>(workers)
                var winner: T? = null
                try {
                    batch.forEach { server -> results.submit { authenticate(server, timeoutMs, gate) } }
                    for (ignored in batch.indices) {
                        while (true) {
                            if (cancelled()) throw CancellationException("FPTN startup cancelled")
                            val wait = batchDeadline - System.nanoTime()
                            if (wait <= 0) break
                            val completed = results.poll(minOf(wait, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
                                ?: continue
                            try {
                                winner = completed.get()
                            } catch (failure: ExecutionException) {
                                val cause = failure.cause ?: failure
                                when (cause) {
                                    is FptnCredentialRejected -> rejected = cause
                                    is FptnRetryableEndpointFailure -> {
                                        if (lastFailure.message != "FPTN authentication failed" ||
                                            cause.message == "FPTN authentication failed") lastFailure = cause
                                    }
                                    else -> throw cause
                                }
                            }
                            break
                        }
                        if (winner != null || System.nanoTime() >= batchDeadline) break
                    }
                } finally {
                    gate.close()
                    if (cancelled()) winner = null
                    finishBatch(winner, gate)
                }
                if (cancelled()) throw CancellationException("FPTN startup cancelled")
                winner?.let { return it }
            }
            rejected?.let { throw it }
        }
        throw lastFailure
    } finally {
        workers.shutdownNow()
    }
}
