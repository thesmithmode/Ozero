package ru.ozero.engineopera

import android.os.Build
import java.util.concurrent.TimeUnit

internal object OperaProcessCompat {
    fun isAlive(process: Process, sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        if (requiresLegacyMethods(sdkInt)) legacyIsAlive(process) else process.isAlive

    fun waitForExit(process: Process, timeoutMs: Long, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        if (!requiresLegacyMethods(sdkInt)) return process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        val started = System.nanoTime()
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        while (legacyIsAlive(process)) {
            val remainingNanos = timeoutNanos - (System.nanoTime() - started)
            if (remainingNanos <= 0) return false
            val sleepMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceIn(1L, POLL_INTERVAL_MS)
            Thread.sleep(sleepMs)
        }
        return true
    }

    // On Android 24/25 only a best-effort destroy is available. Callers still verify exit.
    fun forceStop(process: Process, sdkInt: Int = Build.VERSION.SDK_INT) {
        if (requiresLegacyMethods(sdkInt)) process.destroy() else process.destroyForcibly()
    }

    private fun legacyIsAlive(process: Process): Boolean = try {
        process.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    private fun requiresLegacyMethods(sdkInt: Int): Boolean = sdkInt in 1 until Build.VERSION_CODES.O

    private const val POLL_INTERVAL_MS = 20L
}
