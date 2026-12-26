package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverRestoreMatrixTest {
    @Test
    fun `every retry outcome leaves Karing off`() = runBlocking {
        val route = DesktopVpnRouteOwner("tun0", "karing", 7)
        val outcomes = listOf(
            DesktopEngineStartOutcome.Started,
            DesktopEngineStartOutcome.Cancelled,
            DesktopEngineStartOutcome.Rejected,
            DesktopEngineStartOutcome.Failed(true, "failed"),
            DesktopEngineStartOutcome.Failed(false, "cleanup pending"),
        )
        for (outcome in outcomes) {
            var connected = true
            val commands = mutableListOf<Boolean>()
            val handover = KaringHandover(
                linuxPreflight = { route.takeIf { connected } },
                snapshot = { if (connected) setOf(route) else emptySet() },
                send = {
                    commands += it
                    connected = it
                    true
                },
                windows = { false },
                pause = {},
            )
            assertEquals(outcome, handover.start(true, true) { outcome })
            assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
            assertEquals(listOf(false), commands)
            assertEquals(false, connected)
        }
    }
}
