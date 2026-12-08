package ru.ozero.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class DesktopEngineSwitchTest {
    @Test
    fun `every previous engine state settles before starting the requested engine`() = runTest {
        for (previousState in State.entries) {
            var state = previousState
            val events = mutableListOf<String>()
            val transition = DesktopEngineSwitch(timeoutMillis = 500, pollMillis = 5)
            val session = DesktopEngineSwitch.Session(
                readState = {
                    val observed = state
                    if (state == State.STOPPING) state = State.STOPPED
                    observed
                },
                cancelStart = {
                    events += "cancel"
                    state = State.ACTIVE_UNVERIFIED
                },
                stop = {
                    events += "stop"
                    state = State.STOPPING
                },
            )

            val result = transition.connect("WARP", listOf(session)) {
                assertEquals(State.STOPPED, state)
                events += "start"
                DesktopEngineStartOutcome.Started
            }

            assertEquals(DesktopEngineStartOutcome.Started, result)
            val expected = when (previousState) {
                State.STARTING -> listOf("cancel", "stop", "start")
                State.ACTIVE_UNVERIFIED, State.VERIFIED, State.FAILED -> listOf("stop", "start")
                State.STOPPING, State.STOPPED -> listOf("start")
            }
            assertEquals(expected, events, previousState.name)
        }
    }

    @Test
    fun `a second connect during cleanup cannot stop or start a second time`() = runTest {
        val cleaning = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var currentState = State.ACTIVE_UNVERIFIED
        val transition = DesktopEngineSwitch(timeoutMillis = 500, pollMillis = 5)
        val session = DesktopEngineSwitch.Session(
            readState = { currentState },
            cancelStart = {},
            stop = {
                cleaning.complete(Unit)
                finish.await()
                currentState = State.STOPPED
            },
        )
        val first = async { transition.connect("WARP", listOf(session)) { DesktopEngineStartOutcome.Started } }
        cleaning.await()

        val second = transition.connect("WARP", listOf(session)) { error("Second engine started") }
        finish.complete(Unit)

        assertEquals(DesktopEngineStartOutcome.Rejected, second)
        assertEquals(DesktopEngineStartOutcome.Started, first.await())
    }

    @Test
    fun `a different engine cancels a start already in progress before replacing it`() = runTest {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val transition = DesktopEngineSwitch(timeoutMillis = 500, pollMillis = 5)
        var state = State.STOPPED
        val session = DesktopEngineSwitch.Session(
            readState = { state },
            cancelStart = { cancelled.complete(Unit) },
            stop = { state = State.STOPPED },
        )
        val first = async {
            transition.connect("WARP", listOf(session)) {
                state = State.STARTING
                started.complete(Unit)
                cancelled.await()
                state = State.STOPPED
                DesktopEngineStartOutcome.Cancelled
            }
        }
        started.await()

        val next = transition.connect("FPTN", listOf(session)) {
            assertEquals(State.STOPPED, state)
            DesktopEngineStartOutcome.Started
        }

        assertEquals(DesktopEngineStartOutcome.Cancelled, first.await())
        assertEquals(DesktopEngineStartOutcome.Started, next)
    }

    @Test
    fun `timeout and cancellation during cleanup cannot start a new engine`() = runTest {
        val transition = DesktopEngineSwitch(timeoutMillis = 100, pollMillis = 5)
        val stuck = DesktopEngineSwitch.Session(
            readState = { State.STOPPING },
            cancelStart = {},
            stop = { error("Existing cleanup must be allowed to finish") },
        )
        val timedOut = transition.connect("WARP", listOf(stuck)) { error("Engine started before cleanup completed") }

        assertTrue(timedOut is DesktopEngineStartOutcome.Failed)
        assertFalse((timedOut as DesktopEngineStartOutcome.Failed).cleanupComplete)

        var state = State.ACTIVE_UNVERIFIED
        val pending = async {
            transition.connect(
                "WARP",
                listOf(
                    DesktopEngineSwitch.Session(
                        readState = { state },
                        cancelStart = {},
                        stop = {
                            state = State.STOPPING
                            delay(50)
                            state = State.STOPPED
                        },
                    ),
                ),
            ) { error("Cancelled engine started") }
        }
        delay(10)
        assertTrue(transition.cancelDuringCleanup())
        assertEquals(DesktopEngineStartOutcome.Cancelled, pending.await())
        assertEquals(State.STOPPED, state)
    }

    @Test
    fun `a failed replacement preserves its failure and leaves the previous engine stopped`() = runTest {
        val transition = DesktopEngineSwitch(timeoutMillis = 500, pollMillis = 5)
        var state = State.ACTIVE_UNVERIFIED
        val session = DesktopEngineSwitch.Session({ state }, {}, { state = State.STOPPED })
        val failure = DesktopEngineStartOutcome.Failed(true, "Replacement failed")

        assertEquals(failure, transition.connect("WARP", listOf(session)) { failure })
        assertEquals(State.STOPPED, state)
    }
}
