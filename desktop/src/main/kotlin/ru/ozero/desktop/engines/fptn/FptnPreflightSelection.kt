package ru.ozero.desktop.engines.fptn

import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Prevents late DNS or startup work from launching after the batch has been retired. */
internal class FptnPreflightGate {
    @Volatile var closed: Boolean = false
        private set

    @Synchronized fun <T> enter(block: () -> T): T {
        if (closed) throw CancellationException("FPTN preflight batch closed")
        return block()
    }

    @Synchronized fun close() {
        closed = true
    }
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
    val failures = FptnPreflightFailures()
    try {
        repeat(2) {
            failures.rejected = null
            for (batch in candidates.chunked(if (automatic) 16 else 1)) {
                checkFptnPreflightCancellation(cancelled)
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) failures.throwFailure()
                val maxSeconds = if (automatic) 10L else 15L
                val timeoutMs = minOf(maxSeconds, (TimeUnit.NANOSECONDS.toMillis(remaining) + 999) / 1000) * 1000
                val batchDeadline = minOf(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs))
                val gate = FptnPreflightGate()
                val results = ExecutorCompletionService<T>(workers)
                var winner: T? = null
                try {
                    batch.forEach { server -> results.submit { authenticate(server, timeoutMs, gate) } }
                    winner = awaitFptnPreflightBatch(results, batch.size, batchDeadline, cancelled, failures)
                } finally {
                    gate.close()
                    if (cancelled()) winner = null
                    finishBatch(winner, gate)
                }
                checkFptnPreflightCancellation(cancelled)
                winner?.let { return it }
            }
            failures.throwRejection()
        }
        failures.throwFailure()
    } finally {
        workers.shutdownNow()
    }
}

private class FptnPreflightFailures {
    var rejected: FptnCredentialRejected? = null
    private var lastFailure: Throwable = FptnRetryableEndpointFailure("FPTN authentication timed out")

    fun record(failure: ExecutionException) {
        val cause = failure.cause ?: failure
        when (cause) {
            is FptnCredentialRejected -> rejected = cause
            is FptnRetryableEndpointFailure -> {
                if (lastFailure.message != "FPTN authentication failed" ||
                    cause.message == "FPTN authentication failed"
                ) {
                    lastFailure = cause
                }
            }
            else -> throw cause
        }
    }

    fun throwRejection() {
        rejected?.let { throw it }
    }

    fun throwFailure(): Nothing = throw (rejected ?: lastFailure)
}

private fun checkFptnPreflightCancellation(cancelled: () -> Boolean) {
    if (cancelled()) throw CancellationException("FPTN startup cancelled")
}

private fun <T : Any> awaitFptnPreflightBatch(
    results: ExecutorCompletionService<T>,
    count: Int,
    deadline: Long,
    cancelled: () -> Boolean,
    failures: FptnPreflightFailures,
): T? {
    repeat(count) {
        val completed = pollFptnPreflight(results, deadline, cancelled) ?: return null
        try {
            return completed.get()
        } catch (failure: ExecutionException) {
            failures.record(failure)
        }
        if (System.nanoTime() >= deadline) return null
    }
    return null
}

private fun <T : Any> pollFptnPreflight(
    results: ExecutorCompletionService<T>,
    deadline: Long,
    cancelled: () -> Boolean,
): Future<T>? {
    while (true) {
        checkFptnPreflightCancellation(cancelled)
        val wait = deadline - System.nanoTime()
        if (wait <= 0) return null
        val completed = results.poll(minOf(wait, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
        if (completed != null) return completed
    }
}
