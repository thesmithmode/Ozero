package ru.ozero.desktop.vpn.windows

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal object BoundedProcessOutput {
    private const val OUTPUT_DRAIN_TIMEOUT_MILLIS = 2_000L
    private const val READ_BUFFER_BYTES = 1_024

    fun run(
        startProcess: () -> Process,
        timeoutMillis: Long,
        maximumOutputBytes: Int,
        failOnNonZeroExit: Boolean = true,
        timeoutMessage: String = "Windows system command timed out.",
        nanoTime: () -> Long = System::nanoTime,
    ): String {
        require(timeoutMillis > 0) { "Process timeout must be positive" }
        require(maximumOutputBytes >= 0) { "Maximum process output must not be negative" }
        val process = startProcess()
        val captured = ByteArrayOutputStream(minOf(maximumOutputBytes, READ_BUFFER_BYTES))
        val reader = Executors.newSingleThreadExecutor { task ->
            Thread(task, "ozero-windows-command-output").apply { isDaemon = true }
        }
        val outputDrain = reader.submit {
            process.inputStream.use { input ->
                val buffer = ByteArray(READ_BUFFER_BYTES)
                var retainedBytes = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    val retain = minOf(count, maximumOutputBytes - retainedBytes)
                    if (retain > 0) {
                        captured.write(buffer, 0, retain)
                        retainedBytes += retain
                    }
                }
            }
        }
        try {
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                val failure = IOException(timeoutMessage)
                if (!terminate(process, nanoTime)) {
                    failure.addSuppressed(
                        IOException("Timed-out Windows command is still running."),
                    )
                }
                throw failure
            }
            awaitOutputDrain(outputDrain, process, nanoTime)
            val exitCode = process.exitValue()
            if (failOnNonZeroExit && exitCode != 0) {
                throw IOException("A Windows system command failed with exit code $exitCode.")
            }
            return String(captured.toByteArray(), StandardCharsets.UTF_8)
        } catch (interrupted: InterruptedException) {
            if (!terminate(process, nanoTime)) {
                interrupted.addSuppressed(
                    IOException("Interrupted Windows command is still running."),
                )
            }
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while waiting for a Windows system command.", interrupted)
        } finally {
            if (process.isAlive) terminate(process, nanoTime)
            reader.shutdownNow()
            try {
                reader.awaitTermination(OUTPUT_DRAIN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun awaitOutputDrain(outputDrain: Future<*>, process: Process, nanoTime: () -> Long) {
        try {
            outputDrain.get(OUTPUT_DRAIN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (failure: TimeoutException) {
            val outputFailure = IOException(
                "Windows system command output did not close after process exit.",
                failure,
            )
            if (!terminate(process, nanoTime)) {
                outputFailure.addSuppressed(IOException("Windows system command could not be terminated."))
            }
            throw outputFailure
        } catch (failure: ExecutionException) {
            throw IOException("Could not read Windows system command output.", failure.cause)
        }
    }

    private fun terminate(process: Process, nanoTime: () -> Long): Boolean {
        var interrupted = Thread.interrupted()
        runCatching { process.toHandle().descendants().forEach { it.destroyForcibly() } }
        runCatching { process.destroyForcibly() }
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(OUTPUT_DRAIN_TIMEOUT_MILLIS)
        try {
            while (process.isAlive) {
                val remaining = deadline - nanoTime()
                if (remaining <= 0) break
                try {
                    process.waitFor(remaining, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            runCatching { process.inputStream.close() }
            if (interrupted) Thread.currentThread().interrupt()
        }
        return !process.isAlive
    }
}
