package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverRestoreVerificationTest {
    private val route = DesktopVpnRouteOwner("tun0", "Karing")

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
        assertSame(cancelled, runCatching { handover.finish(false, true) }.exceptionOrNull())
        assertEquals(listOf(false, true), commands)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }
}
