package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLogStore

@OptIn(ExperimentalTestApi::class)
internal class MainConnectionLogRetentionTest : MainOrchestrationFixture() {
    @Test
    fun `failed connection state survives eviction of its recent error log entry`() {
        val log = DesktopLogStore(home.resolve("logs/desktop.log"))
        val connection = DesktopWarpConnection(startupOutcomeProvider = { _, _ ->
            DesktopWarpConnection.StartupOutcome.Failed(IOException("synthetic startup failure"))
        })
        val fixture = DesktopAppTestFixture(home, logStore = log, warpConnection = connection)
        app(SettingsDestination.Logs, fixture) {
            val slot = localWarpSlot("Local")
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(slot.profile, slot.name).get(5, TimeUnit.SECONDS),
            )
            awaitState {
                renderedState.warpConnectionSnapshot.state == DesktopWarpConnection.State.FAILED &&
                    renderedState.desktopLogEntries.any { "WARP" in it && "ERROR" in it }
            }
            val errors = log.readRecent().filter { "WARP" in it && "ERROR" in it }
            assertTrue(errors.isNotEmpty())
            repeat(DesktopLogStore.MAX_RECENT_LINES) {
                log.append(DesktopLogStore.Level.INFO, "Fixture", "later-event-$it")
            }
            runOnIdle { renderedState.refreshDesktopLogs() }
            val lastEvent = "later-event-${DesktopLogStore.MAX_RECENT_LINES - 1}"
            awaitState { renderedState.desktopLogEntries.any { lastEvent in it } }
            val recent = log.readRecent()
            assertEquals(DesktopLogStore.MAX_RECENT_LINES, recent.size)
            assertFalse(recent.any { it in errors })
            assertFalse(renderedState.desktopLogEntries.any { it in errors })
            assertEquals(DesktopWarpConnection.State.FAILED, renderedState.warpConnectionSnapshot.state)
            assertEquals(DesktopWarpConnection.State.FAILED, connection.snapshot().state)
        }
    }
}
