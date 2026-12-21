package ru.ozero.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class DesktopEngineSwitchCancelRemainingTest {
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
}
