package ru.ozero.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopLogStore

internal class DesktopDiagnosticOrderingTest : MainDesktopActionFixture() {
    @Test
    fun `clear and refresh respect the order of pending diagnostic writes`() = runBlocking {
        with(desktop) {
            withContext(Dispatchers.Main) {
                navigationState.openHomeDestination(SettingsDestination.Logs)
                repeat(12) {
                    recordDesktopEvent(DesktopLogStore.Level.INFO, "Test", "before-clear-$it")
                    refreshDesktopLogs()
                }
                recordDesktopFailure("Test", "before-clear-failure", IllegalStateException("before-clear"))
                clearDesktopLogs()
                recordDesktopEvent(DesktopLogStore.Level.INFO, "Test", "after-clear")
                refreshDesktopLogs()
            }
            coroutineScope.coroutineContext.job.children.toList().joinAll()
            val stored = desktopLogStore.readRecent()
            assertTrue(stored.single().endsWith("after-clear"))
            assertEquals(stored, desktopLogEntries)
            assertNull(desktopLogError)
        }
    }
}
