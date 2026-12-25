package ru.ozero.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopEngineSwitch.ConnectionLifecycleState
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class DesktopEngineSwitchCancelRemainingTest {
    @Test
    fun `cancel by engine name during cleanup preserves every remaining owner`() = runTest {
        val transition = DesktopEngineSwitch()
        val owner = checkNotNull(transition.registerCancellation("WARP"))
        assertEquals(ConnectionLifecycleState.IDLE, owner.state)
        val stopping = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var current = State.VERIFIED
        val first = DesktopEngineSwitch.Session({ current }, {}, {
            stopping.complete(Unit)
            release.await()
            current = State.STOPPED
        })
        val retained = DesktopEngineSwitch.Session({ State.VERIFIED }, {}, { error("Must preserve this owner") })
        val result = async {
            transition.connect("WARP", listOf(first, retained), owner) { error("Cancelled start") }
        }
        stopping.await()
        assertEquals(ConnectionLifecycleState.STOPPING, owner.state)
        assertFalse(owner.commit())
        assertEquals(true, transition.cancelAttempt("WARP"))
        release.complete(Unit)
        assertEquals(DesktopEngineStartOutcome.Cancelled, result.await())
        assertEquals(ConnectionLifecycleState.CANCELLED, owner.state)
        assertFalse(owner.beginVerification())
        transition.releaseCancellation(owner)
    }

    @Test
    fun `a cancelled verification cannot commit or alter the next reservation`() = runTest {
        val transition = DesktopEngineSwitch()
        val first = checkNotNull(transition.registerCancellation("WARP"))
        val cancelled = transition.connect("WARP", emptyList(), first) {
            assertEquals(ConnectionLifecycleState.STARTING, first.state)
            assertTrue(first.beginVerification())
            assertFalse(first.beginVerification())
            assertEquals(ConnectionLifecycleState.VERIFYING, first.state)
            var cancellations = 0
            assertTrue(transition.cancelAttempt(first) { cancellations++ })
            assertEquals(1, cancellations)
            assertFalse(first.commit())
            DesktopEngineStartOutcome.Cancelled
        }
        assertEquals(DesktopEngineStartOutcome.Cancelled, cancelled)
        transition.releaseCancellation(first)
        val next = checkNotNull(transition.registerCancellation("WARP"))
        val started = transition.connect("WARP", emptyList(), next) {
            assertFalse(transition.cancelAttempt(first) { error("Stale owner") })
            assertTrue(next.beginVerification())
            assertTrue(next.commit())
            DesktopEngineStartOutcome.Started
        }
        assertEquals(DesktopEngineStartOutcome.Started, started)
        assertEquals(ConnectionLifecycleState.CONNECTED, next.state)
        assertFalse(next.cancel())
        transition.releaseCancellation(next)
    }

    @Test
    fun `failed attempts refuse a late commit`() = runTest {
        val transition = DesktopEngineSwitch()
        val owner = checkNotNull(transition.registerCancellation("FPTN"))
        val failure = DesktopEngineStartOutcome.Failed(true, "unavailable")
        assertEquals(failure, transition.connect("FPTN", emptyList(), owner) { failure })
        assertEquals(ConnectionLifecycleState.FAILED, owner.state)
        assertFalse(owner.commit())
        assertFalse(owner.onCancel { error("Late cancellation") })
        transition.releaseCancellation(owner)
    }

    @Test
    fun `cancellation leaves remaining sessions for a later retry`() = runTest {
        val transition = DesktopEngineSwitch()
        val stopping = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var firstState = State.VERIFIED
        var secondState = State.VERIFIED
        var secondStops = 0
        val first = DesktopEngineSwitch.Session(
            readState = { firstState },
            cancelStart = { error("Unexpected cancellation") },
            stop = {
                stopping.complete(Unit)
                release.await()
                firstState = State.STOPPED
            },
        )
        val second = DesktopEngineSwitch.Session(
            readState = { secondState },
            cancelStart = { error("Unexpected cancellation") },
            stop = {
                secondStops++
                secondState = State.STOPPED
            },
        )
        val sessions = listOf(first, second)
        val attempt = async { transition.connect("WARP", sessions) { error("Cancelled start") } }
        stopping.await()
        assertTrue(transition.cancelDuringCleanup())
        release.complete(Unit)
        assertEquals(DesktopEngineStartOutcome.Cancelled, attempt.await())
        assertEquals(State.VERIFIED, secondState)
        assertEquals(0, secondStops)

        val retry = transition.connect("WARP", sessions) { DesktopEngineStartOutcome.Started }
        assertEquals(DesktopEngineStartOutcome.Started, retry)
        assertEquals(State.STOPPED, firstState)
        assertEquals(State.STOPPED, secondState)
        assertEquals(1, secondStops)
    }

    @Test
    fun `cancelling a switch cannot turn an in-flight cleanup failure into clean cancellation`() = runTest {
        val transition = DesktopEngineSwitch()
        val stopping = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var state = State.VERIFIED
        var nextStops = 0
        val session = DesktopEngineSwitch.Session(
            readState = { state },
            cancelStart = { error("Not starting") },
            stop = {
                stopping.complete(Unit)
                release.await()
                state = State.FAILED
            },
        )
        val untouched = DesktopEngineSwitch.Session({ State.VERIFIED }, {}, { nextStops++ })
        val attempt = async {
            transition.connect("WARP", listOf(session, untouched)) { error("Must not start a new tunnel") }
        }
        stopping.await()
        assertTrue(transition.cancelDuringCleanup())
        release.complete(Unit)

        val failure = assertInstanceOf(DesktopEngineStartOutcome.Failed::class.java, attempt.await())
        assertFalse(failure.cleanupComplete)
        assertEquals(0, nextStops)
        assertEquals(State.FAILED, state)
    }
}
