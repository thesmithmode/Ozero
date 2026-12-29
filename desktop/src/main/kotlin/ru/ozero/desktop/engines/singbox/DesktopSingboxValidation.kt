package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.util.concurrent.TimeUnit

internal class ValidationStageIOException(val stage: String) : IOException()

internal fun throwIfInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("sing-box startup interrupted")
}

/** Waits for the checker while preserving its stage and retiring it on failure. */
internal fun awaitSingboxValidation(
    process: Process,
    timeoutSeconds: Long,
    capture: (Process) -> Unit,
    deliver: (Process, (String) -> Unit) -> Unit,
    terminate: (Process) -> Unit,
): Boolean {
    var stage = "output"
    try {
        capture(process)
        throwIfInterrupted()
        deliver(process) { stage = it }
        stage = "wait"
        return !process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        terminate(process)
        throw error
    } catch (_: IOException) {
        terminate(process)
        throw ValidationStageIOException(stage)
    } catch (error: Exception) {
        terminate(process)
        throw error
    }
}
