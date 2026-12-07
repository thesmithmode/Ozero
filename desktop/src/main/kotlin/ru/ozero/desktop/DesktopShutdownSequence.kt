package ru.ozero.desktop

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
        } catch (_: Throwable) {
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
        } catch (_: Throwable) {
            false
        }
    }
}
