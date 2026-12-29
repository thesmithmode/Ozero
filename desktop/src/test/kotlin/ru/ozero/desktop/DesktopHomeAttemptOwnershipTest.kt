package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class DesktopHomeAttemptOwnershipTest : MainDesktopActionFixture() {
    @Test
    fun `cancelling the home attempt does not cancel a different queued settings start`() {
        val replacement = CompletableFuture<Deferred<DesktopEngineStartOutcome>>()
        with(desktop) {
            physicalNetwork = { listOf("fixture-network") }
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            userPreferences = userPreferences.copy(manualEngineId = "WARP")
            assertTrue(routingEditor.applyFullTunnelPreset())
            takeoverRouteSnapshot = {
                // The old Home attempt is starting. Queue a different settings switch before pressing Cancel.
                val queued = coroutineScope.async(start = CoroutineStart.UNDISPATCHED) {
                    engineSwitch.connect("FPTN", emptyList()) { DesktopEngineStartOutcome.Started }
                }
                check(autoConnectCoordinator.cancel()) // never allow real WARP registration
                replacement.complete(queued)
                emptySet()
            }
            connectDesktopEngine()
            val next = replacement.get(5, TimeUnit.SECONDS)
            assertEquals(DesktopEngineStartOutcome.Started, runBlocking { next.await() })
            awaitUi { !autoConnectPending }
            assertNull(profileError)
            assertNull(warpRegistrationJob)
        }
    }

    @Test
    fun `stale cancellation after a same-engine retry cannot cancel or signal the new owner`() = runTest {
        val switch = DesktopEngineSwitch()
        val old = checkNotNull(switch.registerCancellation("FPTN"))
        switch.releaseCancellation(old)
        val next = checkNotNull(switch.registerCancellation("FPTN"))
        val completion = CompletableDeferred<Unit>()
        val started = async(start = CoroutineStart.UNDISPATCHED) {
            switch.connect("FPTN", emptyList(), next) {
                completion.await()
                check(next.commit())
                DesktopEngineStartOutcome.Started
            }
        }
        assertFalse(switch.cancelAttempt(old) { error("Signalled replacement") })
        assertFalse(next.isCancelled)
        completion.complete(Unit)
        assertEquals(DesktopEngineStartOutcome.Started, started.await())
        assertFalse(switch.cancelAttempt(next) { error("Signalled committed startup") })
    }

    @Test
    fun `a queued cancellation cannot signal its predecessor's running owner`() = runTest {
        val switch = DesktopEngineSwitch()
        val first = checkNotNull(switch.registerCancellation("WARP"))
        val next = checkNotNull(switch.registerCancellation("FPTN"))
        val completion = CompletableDeferred<Unit>()
        val started = async(start = CoroutineStart.UNDISPATCHED) {
            switch.connect("WARP", emptyList(), first) {
                completion.await()
                check(first.commit())
                DesktopEngineStartOutcome.Started
            }
        }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            switch.connect("FPTN", emptyList(), next) { error("Cancelled attempt started") }
        }
        assertTrue(switch.cancelAttempt(next) { error("Signalled WARP") })
        assertEquals(DesktopEngineStartOutcome.Cancelled, waiting.await())
        completion.complete(Unit)
        assertEquals(DesktopEngineStartOutcome.Started, started.await())
    }

    @Test
    fun `cancel before switch registration leaves existing sessions untouched`() = runTest {
        val switch = DesktopEngineSwitch()
        val owner = checkNotNull(switch.registerCancellation("FPTN"))
        assertTrue(switch.cancelAttempt(owner) { error("No engine running for this caller") })
        val existing = DesktopEngineSwitch.Session(
            { State.VERIFIED }, { error("Cancelled previous session") }, { error("Stopped previous session") },
        )
        assertEquals(
            DesktopEngineStartOutcome.Cancelled,
            switch.connect("FPTN", listOf(existing), owner) { error("Cancelled attempt started") },
        )
    }
}
