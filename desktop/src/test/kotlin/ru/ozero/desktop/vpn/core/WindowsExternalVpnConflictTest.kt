package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class WindowsExternalVpnConflictTest {
    @Test
    fun `foreign routed adapter blocks before startup and retry succeeds after manual disconnect`() = runBlocking {
        val route = DesktopVpnRouteOwner("Work tunnel", "WireGuard Tunnel", 17)
        var active = true
        var starts = 0
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { emptySet() },
            send = { error("Foreign VPN must not be disconnected") },
            windows = { true },
            windowsExternalProbe = { if (active) setOf(route) else emptySet() },
        )
        val failure = handover.start(false, true) {
            starts++
            DesktopEngineStartOutcome.Started
        } as DesktopEngineStartOutcome.Failed
        assertEquals(0, starts)
        assertEquals("ROUTE_CONFLICT", failure.errorCode)
        assertEquals("Work tunnel", failure.conflictInterface)
        assertEquals("WireGuard Tunnel", failure.conflictAdapterDescription)
        assertNull(failure.conflictOwner)
        val prompt = checkNotNull(desktopRouteConflictPrompt("WARP", failure))
        assertFalse(prompt.canAutomaticallyHandover)
        assertTrue(desktopRouteConflictTitle(prompt).contains("Work tunnel"))
        assertTrue(desktopRouteConflictTitle(prompt).contains("WireGuard Tunnel"))
        active = false
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(false, true) {
                starts++
                DesktopEngineStartOutcome.Started
            }
        )
        assertEquals(1, starts)
    }

    @Test
    fun `probe failure blocks startup and never sends handover command`() = runBlocking {
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { emptySet() },
            send = { error("Unexpected command") },
            windows = { true },
            windowsExternalProbe = { error("probe failure") },
        )
        val failure = handover.start(true, true) { error("Unexpected start") } as DesktopEngineStartOutcome.Failed
        assertEquals("ROUTING_POLICY_UNVERIFIED", failure.errorCode)
        assertTrue(failure.cleanupComplete)
    }

    @Test
    fun `linux and non system connections never invoke Windows probe`() = runBlocking {
        for ((windows, systemVpn) in listOf(false to true, true to false)) {
            val handover = KaringHandover(
                linuxPreflight = null,
                snapshot = { emptySet() },
                send = { error("Unexpected command") },
                windows = { windows },
                windowsExternalProbe = { error("Unexpected Windows probe") },
            )
            assertEquals(
                DesktopEngineStartOutcome.Started,
                handover.start(false, systemVpn) {
                    DesktopEngineStartOutcome.Started
                }
            )
        }
    }

    @Test
    fun `verified Karing remains on its existing handover path`() = runBlocking {
        val route = DesktopVpnRouteOwner("Karing", "Karing Tunnel", 12)
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { setOf(route) },
            send = { error("No handover requested") },
            windows = { true },
            windowsOwnerVerified = { true },
            windowsExternalProbe = { setOf(route) },
        )
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(false, true) {
                DesktopEngineStartOutcome.Started
            }
        )
    }

    @Test
    fun `Karing name without proof is not permission to disconnect`() = runBlocking {
        val route = DesktopVpnRouteOwner("Karing", "Karing Tunnel", 12)
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { setOf(route) },
            send = { error("Unverified owner must not be disconnected") },
            windows = { true },
            windowsOwnerVerified = { false },
            windowsExternalProbe = { setOf(route) },
        )
        val failure = handover.start(true, true) { error("Unexpected start") } as DesktopEngineStartOutcome.Failed
        val prompt = checkNotNull(desktopRouteConflictPrompt("WARP", failure))
        assertFalse(prompt.canAutomaticallyHandover)
        assertNull(prompt.ownerName)
        assertEquals("Karing Tunnel", prompt.adapterDescription)
    }
}
