package ru.ozero.app.warp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WarpRuntimeShutdownCoordinatorTest {
    @Test
    fun requestSchedulesWatchdogAndCleanupOnlyOnce() {
        val tasks = mutableListOf<Pair<String, () -> Unit>>()
        val coordinator = WarpRuntimeShutdownCoordinator(
            cleanup = { true },
            terminateProcess = {},
            waitForTimeout = {},
            launchTask = { name, task -> tasks += name to task },
        )

        coordinator.request()
        coordinator.request()

        assertEquals(listOf("warp-runtime-watchdog", "warp-runtime-cleanup"), tasks.map { it.first })
    }

    @Test
    fun successfulCleanupPreventsWatchdogTermination() {
        val tasks = mutableListOf<() -> Unit>()
        var terminations = 0
        val coordinator = WarpRuntimeShutdownCoordinator(
            cleanup = { true },
            terminateProcess = { terminations++ },
            waitForTimeout = {},
            launchTask = { _, task -> tasks += task },
        )
        coordinator.request()

        tasks[1]() // cleanup finishes first
        tasks[0]() // watchdog expires afterward

        assertEquals(0, terminations)
    }

    @Test
    fun unsuccessfulOrThrowingCleanupTerminatesOnceEvenIfWatchdogRuns() {
        listOf<() -> Boolean>({ false }, { error("cleanup failed") }).forEach { cleanup ->
            val tasks = mutableListOf<() -> Unit>()
            var terminations = 0
            val coordinator = WarpRuntimeShutdownCoordinator(
                cleanup = cleanup,
                terminateProcess = { terminations++ },
                waitForTimeout = {},
                launchTask = { _, task -> tasks += task },
            )
            coordinator.request()

            tasks[1]() // failed cleanup requests termination
            tasks[0]() // watchdog must not request it twice

            assertEquals(1, terminations)
        }
    }

    @Test
    fun watchdogCanWinWhileCleanupIsStillRunning() {
        val tasks = mutableListOf<() -> Unit>()
        var terminations = 0
        val coordinator = WarpRuntimeShutdownCoordinator(
            cleanup = { true },
            terminateProcess = { terminations++ },
            waitForTimeout = {},
            launchTask = { _, task -> tasks += task },
        )
        coordinator.request()

        tasks[0]() // timeout while cleanup has not run
        tasks[1]() // late successful cleanup cannot undo termination

        assertEquals(1, terminations)
    }

    @Test
    fun cleanupCompletionAndWatchdogRaceTerminatesAtMostOnce() {
        repeat(30) {
            val tasks = mutableListOf<() -> Unit>()
            var terminations = 0
            val coordinator = WarpRuntimeShutdownCoordinator(
                cleanup = { true },
                terminateProcess = { synchronized(tasks) { terminations++ } },
                waitForTimeout = {},
                launchTask = { _, task -> tasks += task },
            )
            coordinator.request()
            val watchdog = Thread(tasks[0])
            val cleanup = Thread(tasks[1])
            watchdog.start()
            cleanup.start()
            watchdog.join()
            cleanup.join()

            assertTrue(terminations <= 1)
        }
    }
}
