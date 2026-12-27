package ru.ozero.desktop

import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class DesktopDelayedHandoverPromptTest : MainDesktopActionFixture() {
    private val prompt = DesktopRouteConflictPrompt("FPTN", "tun0", "Office", DesktopVpnHandoverManager.NETWORK_MANAGER)

    @ParameterizedTest
    @ValueSource(strings = ["WARP", "FPTN"])
    fun `a delayed conflict cannot replace the newer attempt's feedback`(replacement: String) {
        val state = desktop
        SwingUtilities.invokeAndWait {
            queueCompletedConflict()
            // The old callback is queued on this EDT. Admit and finish B before allowing it to run.
            val next = checkNotNull(state.engineSwitch.registerCancellation(replacement))
            runBlocking {
                state.engineSwitch.connect(replacement, emptyList(), next) { DesktopEngineStartOutcome.Started }
            }
            state.engineSwitch.releaseCancellation(next)
            state.handoverRetryInProgress = true
            state.handoverRetryError = "New attempt"
        }
        SwingUtilities.invokeAndWait {
            assertNull(state.handoverPrompt)
            assertTrue(state.handoverRetryInProgress)
            assertEquals("New attempt", state.handoverRetryError)
        }
    }

    @Test
    fun `a completed conflict still reaches the UI if no other attempt superseded it`() {
        val state = desktop
        SwingUtilities.invokeAndWait { queueCompletedConflict() }
        SwingUtilities.invokeAndWait {
            assertEquals(prompt, state.handoverPrompt)
            assertFalse(state.handoverRetryInProgress)
        }
    }

    @Test
    fun `a displayed stale prompt cannot stop a newer connection`() {
        val state = desktop
        SwingUtilities.invokeAndWait { queueCompletedConflict() }
        SwingUtilities.invokeAndWait { assertEquals(prompt, state.handoverPrompt) }
        runBlocking {
            state.engineSwitch.connect("WARP", emptyList()) { DesktopEngineStartOutcome.Started }
        }
        var stopped = false
        state.switchSessionsByOwner["POLICY"] = DesktopEngineSwitch.Session(
            readState = { State.VERIFIED },
            cancelStart = {},
            stop = { stopped = true },
        )
        assertEquals(DesktopEngineStartOutcome.Rejected, state.retryDesktopManualHandover(prompt).join())
        assertFalse(stopped)
    }

    @Test
    fun `a changed selection suppresses a queued route conflict`() {
        val valid = java.util.concurrent.atomic.AtomicBoolean(true)
        SwingUtilities.invokeAndWait {
            queueCompletedConflict(valid::get)
            valid.set(false)
        }
        SwingUtilities.invokeAndWait { assertNull(desktop.handoverPrompt) }
    }

    @Test
    fun `a displayed prompt cannot retry after its selection changes`() {
        val valid = java.util.concurrent.atomic.AtomicBoolean(true)
        SwingUtilities.invokeAndWait { queueCompletedConflict(valid::get) }
        SwingUtilities.invokeAndWait { assertEquals(prompt, desktop.handoverPrompt) }
        valid.set(false)
        assertEquals(DesktopEngineStartOutcome.Rejected, desktop.retryDesktopManualHandover(prompt).join())
    }

    @Test
    fun `a replaced prompt cannot retry using a newer selection guard`() {
        SwingUtilities.invokeAndWait { queueCompletedConflict() }
        SwingUtilities.invokeAndWait { assertEquals(prompt, desktop.handoverPrompt) }
        desktop.handoverSelectionCurrent = prompt.copy(engineId = "WARP") to { true }
        assertEquals(DesktopEngineStartOutcome.Rejected, desktop.retryDesktopManualHandover(prompt).join())
    }

    private fun queueCompletedConflict(current: () -> Boolean = { true }) {
        val switch = desktop.engineSwitch
        val old = checkNotNull(switch.registerCancellation(prompt.engineId))
        runBlocking {
            switch.connect(prompt.engineId, emptyList(), old) {
                DesktopEngineStartOutcome.Failed(true, "Conflict", "ROUTE_CONFLICT")
            }
        }
        switch.releaseCancellation(old)
        desktop.queueDesktopHandoverPrompt(old, prompt, selectionCurrent = current)
    }
}
