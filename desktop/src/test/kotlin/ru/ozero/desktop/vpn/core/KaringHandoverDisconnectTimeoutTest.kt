package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverDisconnectTimeoutTest {
    @Test
    fun `ambiguous disconnect never starts over another or unknown owner`() = runBlocking {
        val route = DesktopVpnRouteOwner("tun0", "Karing")
        val foreign = DesktopVpnRouteOwner("tun1", "Other")
        val conflict = DesktopEngineStartOutcome.Failed(
            true, "conflict", "ROUTE_CONFLICT", "tun0", "karing",
        )
        for (finalObservation in listOf(null, setOf(foreign))) {
            val commands = mutableListOf<Boolean>()
            var observations = 0
            var pauses = 0
            var starts = 0
            val handover = KaringHandover(
                linuxPreflight = null,
                snapshot = {
                    if (commands.isEmpty()) {
                        setOf(route)
                    } else {
                        disconnectObservation(observations++, finalObservation)
                    }
                },
                send = {
                    commands += it
                    true
                },
                windows = { false },
                pause = { pauses++ },
                restorePause = {},
            )

            val result = handover.start(true, true) {
                starts++
                conflict
            } as DesktopEngineStartOutcome.Failed
            assertEquals("ROUTE_CONFLICT", result.errorCode)
            assertEquals(1, starts)
            assertEquals(12, pauses)
            assertEquals(14, observations)
            assertEquals(listOf(false), commands)
            assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
            assertEquals(
                DesktopEngineStartOutcome.Started,
                handover.start(false, false) { DesktopEngineStartOutcome.Started },
            )
        }
    }

    private fun disconnectObservation(
        index: Int,
        finalObservation: Set<DesktopVpnRouteOwner>?,
    ): Set<DesktopVpnRouteOwner>? =
        when {
            index >= 13 -> finalObservation
            index % 2 == 0 -> emptySet()
            else -> null
        }
}
