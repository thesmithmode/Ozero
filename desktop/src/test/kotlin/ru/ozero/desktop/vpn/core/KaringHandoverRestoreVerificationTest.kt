package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverRestoreVerificationTest {
    private val route = DesktopVpnRouteOwner("tun0", "Karing", 7)

    @Test
    fun `recreated Linux tunnel requires agreement on its current identity`() = runBlocking {
        val recreated = route.copy(interfaceIndex = 8)
        for (verified in listOf(recreated, route, recreated.copy(interfaceName = "TUN0"))) {
            val commands = mutableListOf<Boolean>()
            val handover = KaringHandover(
                linuxPreflight = { if (commands.lastOrNull() == true) verified else route },
                snapshot = {
                    when (commands.lastOrNull()) {
                        null -> setOf(route)
                        false -> emptySet()
                        true -> setOf(recreated)
                    }
                },
                send = {
                    commands += it
                    true
                },
                windows = { false },
                pause = {},
                restorePause = {},
            )
            assertEquals(
                DesktopEngineStartOutcome.Started,
                handover.start(true, true) { DesktopEngineStartOutcome.Started },
            )
            val expected = if (verified == recreated) KaringRestoreResult.RESTORED else KaringRestoreResult.FAILED
            assertEquals(expected, handover.finish(false, true))
            assertEquals(listOf(false, true), commands)
        }
    }

    @Test
    fun `restoration cannot claim a route when privileged ownership inspection fails`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = {
                if (commands.lastOrNull() == true) throw IllegalStateException("inspection unavailable")
                route
            },
            snapshot = { if (commands.lastOrNull() == false) emptySet() else setOf(route) },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )

        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, true) { DesktopEngineStartOutcome.Started },
        )
        assertEquals(KaringRestoreResult.FAILED, handover.finish(false, true))
        assertEquals(listOf(false, true), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `cancellation during restoration verification releases handover ownership`() = runBlocking {
        val commands = mutableListOf<Boolean>()
        val cancelled = CancellationException("inspection cancelled")
        val handover = KaringHandover(
            linuxPreflight = {
                if (commands.lastOrNull() == true) throw cancelled
                route
            },
            snapshot = { if (commands.lastOrNull() == false) emptySet() else setOf(route) },
            send = {
                commands += it
                true
            },
            windows = { false },
            pause = {},
            restorePause = {},
        )

        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, true) { DesktopEngineStartOutcome.Started },
        )
        val failure = runCatching { handover.finish(false, true) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(cancelled.message, failure?.message)
        assertEquals(listOf(false, true), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }
}
