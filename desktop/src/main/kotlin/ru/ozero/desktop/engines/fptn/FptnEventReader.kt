package ru.ozero.desktop.engines.fptn

import java.io.BufferedReader
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal fun readBoundedFptnEvent(reader: BufferedReader, maxLength: Int, availableOnly: Boolean = false): String? {
    require(maxLength >= 0)
    val result = StringBuilder(minOf(maxLength, 1024))
    while (true) {
        if (availableOnly && !reader.ready()) return null
        val next = reader.read()
        if (next == -1) return if (result.isEmpty()) null else result.toString()
        if (next == '\n'.code) return result.toString().removeSuffix("\r")
        require(result.length < maxLength) { "FPTN host runner event is too large" }
        result.append(next.toChar())
    }
}

internal fun <T> awaitFptnEvent(
    timeout: Long,
    unit: TimeUnit,
    cancelled: () -> Boolean = { false },
    read: () -> T,
): T {
    require(timeout > 0)
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-fptn-event-reader").apply { isDaemon = true }
    }
    try {
        val future = executor.submit<T> { read() }
        return waitForFptnEvent(future, unit.toNanos(timeout), cancelled)
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        throw failure
    } finally {
        executor.shutdownNow()
    }
}

private fun <T> waitForFptnEvent(
    future: java.util.concurrent.Future<T>,
    timeoutNanos: Long,
    cancelled: () -> Boolean,
): T {
    val started = System.nanoTime()
    while (true) {
        if (cancelled()) throw CancellationException("FPTN startup cancelled")
        val remaining = timeoutNanos - (System.nanoTime() - started)
        if (remaining <= 0) throw java.util.concurrent.TimeoutException("FPTN readiness timed out")
        try {
            return future.get(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            // Recheck cancellation and the original deadline.
        } catch (failure: java.util.concurrent.ExecutionException) {
            throw failure.cause ?: failure
        }
    }
}
