package ru.ozero.desktop

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class DesktopHandoverRetryOwnershipTest {
    @ParameterizedTest
    @EnumSource(State::class, names = ["VERIFIED", "ACTIVE_UNVERIFIED", "FAILED"])
    fun `retry cleans a session that predates its prompt`(initial: State) = runTest {
        val transition = DesktopEngineSwitch()
        val original = checkNotNull(transition.registerCancellation("WARP"))
        transition.connect("WARP", emptyList(), original) { DesktopEngineStartOutcome.Failed(true, "conflict") }
        transition.releaseCancellation(original)
        var state = initial
        val session = DesktopEngineSwitch.Session({ state }, {}, { state = State.STOPPED })
        val guard = transition.retryGuard(original, listOf(session))
        val retry = checkNotNull(transition.registerCancellation("WARP"))
        assertEquals(
            DesktopEngineStartOutcome.Started,
            transition.connect("WARP", listOf(session), retry, allowReplacement = false, retryGuard = guard) {
                assertEquals(State.STOPPED, state)
                DesktopEngineStartOutcome.Started
            },
        )
        transition.releaseCancellation(retry)
    }

    @Test
    fun `newer admitted session prevents stale prompt from cleaning it`() = runTest {
        val transition = DesktopEngineSwitch()
        val original = checkNotNull(transition.registerCancellation("WARP"))
        transition.connect("WARP", emptyList(), original) { DesktopEngineStartOutcome.Failed(true, "conflict") }
        transition.releaseCancellation(original)
        val guard = transition.retryGuard(original, emptyList())
        transition.connect("FPTN", emptyList()) { DesktopEngineStartOutcome.Started }
        var stopped = false
        val session = DesktopEngineSwitch.Session({ State.VERIFIED }, {}, { stopped = true })
        val retry = checkNotNull(transition.registerCancellation("WARP"))
        assertEquals(
            DesktopEngineStartOutcome.Rejected,
            transition.connect("WARP", listOf(session), retry, allowReplacement = false, retryGuard = guard) {
                error("Stale retry started")
            },
        )
        assertFalse(stopped)
        transition.releaseCancellation(retry)
    }

    @Test
    fun `retry rejects sessions activated or replaced after the prompt snapshot`() = runTest {
        for (replace in listOf(false, true)) {
            val transition = DesktopEngineSwitch()
            val original = checkNotNull(transition.registerCancellation("WARP"))
            transition.connect("WARP", emptyList(), original) { DesktopEngineStartOutcome.Failed(true, "conflict") }
            transition.releaseCancellation(original)
            var state = State.STOPPED
            var stopped = false
            val prior = DesktopEngineSwitch.Session({ state }, {}, { stopped = true })
            val guard = transition.retryGuard(original, listOf(prior))
            state = State.VERIFIED
            val current = if (replace) DesktopEngineSwitch.Session({ state }, {}, { stopped = true }) else prior
            val retry = checkNotNull(transition.registerCancellation("WARP"))
            assertEquals(
                DesktopEngineStartOutcome.Rejected,
                transition.connect("WARP", listOf(current), retry, allowReplacement = false, retryGuard = guard) {
                    error("New owner was replaced")
                },
            )
            assertFalse(stopped)
            transition.releaseCancellation(retry)
        }
    }

    @Test
    fun `guard follows retries and auto fallback but rejects a later unrelated start`() = runTest {
        val transition = DesktopEngineSwitch()
        val original = checkNotNull(transition.registerCancellation("WARP"))
        transition.connect("WARP", emptyList(), original) { DesktopEngineStartOutcome.Failed(true, "conflict") }
        transition.releaseCancellation(original)
        val guard = transition.retryGuard(original, emptyList())
        val first = checkNotNull(transition.registerCancellation("WARP"))
        transition.connect("WARP", emptyList(), first, allowReplacement = false, retryGuard = guard) {
            DesktopEngineStartOutcome.Failed(true, "retry failed")
        }
        transition.releaseCancellation(first)
        val fallback = checkNotNull(transition.registerCancellation("FPTN"))
        assertEquals(
            DesktopEngineStartOutcome.Failed(true, "fallback failed"),
            transition.connect("FPTN", emptyList(), fallback, allowReplacement = false, retryGuard = guard) {
                DesktopEngineStartOutcome.Failed(true, "fallback failed")
            },
        )
        transition.releaseCancellation(fallback)
        transition.connect("GFVPN", emptyList()) { DesktopEngineStartOutcome.Started }
        val next = checkNotNull(transition.registerCancellation("WARP"))
        assertEquals(
            DesktopEngineStartOutcome.Rejected,
            transition.connect("WARP", emptyList(), next, allowReplacement = false, retryGuard = guard) {
                error("Stale retry started")
            },
        )
        transition.releaseCancellation(next)
    }
}
