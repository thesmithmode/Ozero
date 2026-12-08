package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging

internal class DesktopShutdownSequence(
    private val stopPolicy: () -> Boolean,
    private val stopEngines: List<() -> Boolean>,
    private val finishTrafficHistory: (Boolean) -> Unit,
) {
    fun stop(): Boolean {
        val thread = Thread.currentThread()
        var interrupted = Thread.interrupted()

        fun attempt(action: () -> Boolean): Boolean {
            return try {
                action()
            } catch (_: InterruptedException) {
                interrupted = true
                false
            } catch (failure: Throwable) {
                DesktopApplicationExceptionLogging.recordCaught("Shutdown", "Stop desktop component", failure)
                false
            } finally {
                if (Thread.interrupted()) interrupted = true
            }
        }

        try {
            val policyStopped = attempt(stopPolicy)
            val enginesStopped = stopEngines.map(::attempt).all { it }
            val allStopped = policyStopped && enginesStopped
            val historyStopped = try {
                finishTrafficHistory(allStopped)
                true
            } catch (failure: InterruptedException) {
                interrupted = true
                DesktopApplicationExceptionLogging.recordCaught("Shutdown", "Finish traffic history", failure)
                false
            } catch (failure: Throwable) {
                DesktopApplicationExceptionLogging.recordCaught("Shutdown", "Finish traffic history", failure)
                false
            } finally {
                if (Thread.interrupted()) interrupted = true
            }
            return allStopped && historyStopped
        } finally {
            if (Thread.interrupted()) interrupted = true
            if (interrupted) thread.interrupt()
        }
    }
}
