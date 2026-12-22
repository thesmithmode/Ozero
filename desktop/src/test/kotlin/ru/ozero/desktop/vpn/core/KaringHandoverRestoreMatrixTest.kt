package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverRestoreMatrixTest {
    private val route = DesktopVpnRouteOwner("Karing TUN", "Karing Tunnel")

    @Test
    fun `Windows restoration requires a verified process and matching adapter names`() = runBlocking {
        val observations = listOf(
            Triple(route, true, KaringRestoreResult.RESTORED),
            Triple(route, false, KaringRestoreResult.FAILED),
            Triple(route.copy(interfaceName = "Other TUN"), true, KaringRestoreResult.FAILED),
            Triple(route.copy(displayName = "Other Tunnel"), true, KaringRestoreResult.FAILED),
        )
        for ((restored, processVerified, expected) in observations) {
            var dispatched = false
            var reconnect = false
            val commands = mutableListOf<Boolean>()
            val handover = KaringHandover(
                linuxPreflight = null,
                snapshot = {
                    when {
                        reconnect -> setOf(restored)
                        dispatched -> emptySet()
                        else -> setOf(route)
                    }
                },
                send = {
                    commands += it
                    if (it) reconnect = true else dispatched = true
                    true
                },
                windows = { true },
                windowsOwnerVerified = { !reconnect || processVerified },
                pause = {},
                restorePause = {},
            )
            assertEquals(
                DesktopEngineStartOutcome.Started,
                handover.start(true, true) { DesktopEngineStartOutcome.Started },
            )
            assertEquals(expected, handover.finish(false, true))
            assertEquals(listOf(false, true), commands)
            assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
        }
    }

    @Test
    fun `reconnect is sent once while waiting for route confirmation`() = runBlocking {
        val karing = DesktopVpnRouteOwner("tun0", "karing")
        val other = DesktopVpnRouteOwner("tun1", "other")
        for (observed in listOf(null, emptySet(), setOf(other), setOf(karing, other), setOf(karing))) {
            var dispatched = false
            var reconnect = false
            var waits = 0
            val commands = mutableListOf<Boolean>()
            val handover = KaringHandover(
                linuxPreflight = null,
                snapshot = {
                    when {
                        reconnect -> observed
                        dispatched -> emptySet()
                        else -> setOf(karing)
                    }
                },
                send = {
                    commands += it
                    if (it) reconnect = true else dispatched = true
                    true
                },
                windows = { false },
                pause = {},
                restorePause = { waits++ },
            )
            var attempts = 0
            val conflict = DesktopEngineStartOutcome.Failed(true, "conflict", "ROUTE_CONFLICT", "tun0", "karing")
            assertEquals(
                DesktopEngineStartOutcome.Started,
                handover.start(true, true) {
                    if (attempts++ == 0) conflict else DesktopEngineStartOutcome.Started
                },
            )
            val result = handover.finish(false, true)
            val expected = if (observed == setOf(karing)) KaringRestoreResult.RESTORED else KaringRestoreResult.FAILED
            assertEquals(expected, result)
            assertEquals(if (observed?.isEmpty() == true) 12 else 0, waits)
            assertEquals(listOf(false, true), commands)
        }
    }
}
