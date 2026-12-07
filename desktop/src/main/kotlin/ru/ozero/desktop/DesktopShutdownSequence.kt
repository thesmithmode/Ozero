package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging

internal class DesktopShutdownSequence(
    private val stopPolicy: () -> Boolean,
    private val stopEngines: List<() -> Boolean>,
    private val finishTrafficHistory: (Boolean) -> Unit,
) {
    fun stop(): Boolean {
        val policyStopped = attempt(stopPolicy)
        val enginesStopped = stopEngines.map { stopEngine ->
            policyStopped && attempt(stopEngine)
        }.all { it }
        val allStopped = policyStopped && enginesStopped
        val historyStopped = try {
            finishTrafficHistory(allStopped)
            true
        } catch (failure: Throwable) {
            DesktopApplicationExceptionLogging.recordCaught("Shutdown", "Finish traffic history", failure)
            false
        }
        return allStopped && historyStopped
    }

    private fun attempt(action: () -> Boolean): Boolean {
        if (Thread.currentThread().isInterrupted) return false
        return try {
            action()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (failure: Throwable) {
            DesktopApplicationExceptionLogging.recordCaught("Shutdown", "Stop desktop component", failure)
            false
        }
    }
}
