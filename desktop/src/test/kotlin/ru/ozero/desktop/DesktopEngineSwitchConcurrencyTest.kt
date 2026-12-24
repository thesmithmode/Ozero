package ru.ozero.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class DesktopEngineSwitchConcurrencyTest {
    @Test
    fun `idle probe and VPN start reserve before observed state changes`() = runTest {
        val transition = DesktopEngineSwitch()
        val settingsStart = checkNotNull(transition.registerCancellation("WARP"))
        // Settings start has only registered; route preflight has not created any session.
        assertNull(transition.reserveIdleProbe())
        transition.releaseCancellation(settingsStart)
        val probe = checkNotNull(transition.reserveIdleProbe())
        assertNull(transition.registerCancellation("FPTN"))
        assertNull(transition.reserveIdleProbe())
        assertEquals(
            DesktopEngineStartOutcome.Rejected,
            transition.connect("GFVPN", emptyList()) { error("A VPN cannot start during a probe") },
        )
        probe.close()
        val replacement = checkNotNull(transition.reserveIdleProbe())
        probe.close() // A late/double release cannot release the next scan.
        assertNull(transition.registerCancellation("SINGBOX"))
        replacement.close()
        val admitted = checkNotNull(transition.registerCancellation("SINGBOX"))
        transition.releaseCancellation(admitted)
        checkNotNull(transition.reserveIdleProbe()).close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `pending replacement can be cancelled once while previous start remains active`() = runTest {
        val transition = DesktopEngineSwitch(timeoutMillis = 500, pollMillis = 5)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var state = State.STOPPED
        var cancellations = 0
        val session = DesktopEngineSwitch.Session(
            readState = { state },
            cancelStart = { cancellations++ },
            stop = { state = State.STOPPED },
        )
        assertFalse(transition.cancelDuringCleanup())
        val first = async {
            transition.connect("WARP", listOf(session)) {
                state = State.STARTING
                started.complete(Unit)
                finish.await()
                state = State.STOPPED
                DesktopEngineStartOutcome.Cancelled
            }
        }
        started.await()
        assertFalse(transition.cancelDuringCleanup())
        assertEquals(
            DesktopEngineStartOutcome.Rejected,
            transition.connect("WARP", emptyList()) {
                error("Duplicate start")
            },
        )
        val replacement = async {
            transition.connect("FPTN", listOf(session)) { error("Cancelled replacement started") }
        }
        runCurrent()
        assertTrue(cancellations > 0)
        assertEquals(
            DesktopEngineStartOutcome.Rejected,
            transition.connect("HEV", emptyList()) {
                error("Third start")
            },
        )
        assertTrue(transition.cancelDuringCleanup())
        assertFalse(transition.cancelDuringCleanup())
        assertEquals(DesktopEngineStartOutcome.Cancelled, replacement.await())
        finish.complete(Unit)
        assertEquals(DesktopEngineStartOutcome.Cancelled, first.await())
        assertFalse(transition.cancelDuringCleanup())
        assertEquals(
            DesktopEngineStartOutcome.Started,
            transition.connect("HEV", emptyList()) {
                DesktopEngineStartOutcome.Started
            },
        )
    }

    @Test
    fun `a different engine is rejected during cleanup before start begins`() = runTest {
        val transition = DesktopEngineSwitch(timeoutMillis = 500, pollMillis = 5)
        val cleaning = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var state = State.ACTIVE_UNVERIFIED
        val session = DesktopEngineSwitch.Session(
            readState = { state },
            cancelStart = { error("Unexpected cancellation") },
            stop = {
                cleaning.complete(Unit)
                finish.await()
                state = State.STOPPED
            },
        )
        val first = async { transition.connect("WARP", listOf(session)) { DesktopEngineStartOutcome.Started } }
        cleaning.await()
        assertEquals(
            DesktopEngineStartOutcome.Rejected,
            transition.connect("FPTN", emptyList()) {
                error("Concurrent start")
            },
        )
        finish.complete(Unit)
        assertEquals(DesktopEngineStartOutcome.Started, first.await())
    }

    @Test
    fun `stop that leaves a session active fails connect and disconnect`() = runTest {
        val transition = DesktopEngineSwitch(timeoutMillis = 500, pollMillis = 5)
        var stops = 0
        val session = DesktopEngineSwitch.Session(
            readState = { State.VERIFIED },
            cancelStart = { error("Unexpected cancellation") },
            stop = { stops++ },
        )
        val result = transition.connect("WARP", listOf(session)) { error("Start after failed stop") }
        assertTrue(result is DesktopEngineStartOutcome.Failed)
        assertFalse((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
        assertFalse(transition.disconnectSessions(listOf(session)))
        assertEquals(2, stops)
    }

    @Test
    fun `replacement timeout leaves the original start owned until it finishes`() = runTest {
        val transition = DesktopEngineSwitch(timeoutMillis = 100, pollMillis = 5)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var state = State.STOPPED
        var cancellations = 0
        val session = DesktopEngineSwitch.Session(
            readState = { state },
            cancelStart = { cancellations++ },
            stop = { state = State.STOPPED },
        )
        val first = async {
            transition.connect("WARP", listOf(session)) {
                state = State.STARTING
                started.complete(Unit)
                finish.await()
                state = State.STOPPED
                DesktopEngineStartOutcome.Cancelled
            }
        }
        started.await()
        val replacement = transition.connect("FPTN", listOf(session)) { error("Timed out start") }
        assertTrue(replacement is DesktopEngineStartOutcome.Failed)
        assertFalse((replacement as DesktopEngineStartOutcome.Failed).cleanupComplete)
        assertTrue(cancellations > 0)
        assertEquals(
            DesktopEngineStartOutcome.Rejected,
            transition.connect("WARP", emptyList()) {
                error("Original still active")
            },
        )
        finish.complete(Unit)
        assertEquals(DesktopEngineStartOutcome.Cancelled, first.await())
        assertEquals(
            DesktopEngineStartOutcome.Started,
            transition.connect("FPTN", listOf(session)) {
                DesktopEngineStartOutcome.Started
            },
        )
    }

    @ParameterizedTest
    @EnumSource(State::class, names = ["VERIFIED", "ACTIVE_UNVERIFIED"])
    fun `cancelling a switch while the original session stays active never starts the replacement`(
        retainedState: State,
    ) = runTest {
        val transition = DesktopEngineSwitch(timeoutMillis = 100, pollMillis = 5)
        val stopping = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val session = DesktopEngineSwitch.Session(
            readState = { retainedState },
            cancelStart = {},
            stop = {
                stopping.complete(Unit)
                finish.await()
            },
        )
        val attempt = async { transition.connect("WARP", listOf(session)) { error("Cancelled start") } }
        stopping.await()
        assertTrue(transition.cancelDuringCleanup())
        finish.complete(Unit)
        assertEquals(DesktopEngineStartOutcome.Cancelled, attempt.await())
        assertFalse(transition.cancelDuringCleanup())
    }
}
