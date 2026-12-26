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
    fun `verified Karing requires a prompt and revalidates before retry`() = runBlocking {
        val route = DesktopVpnRouteOwner("Karing", "Karing Tunnel", 12)
        var active = true
        val commands = mutableListOf<Boolean>()
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { if (active) setOf(route) else emptySet() },
            send = {
                commands += it
                if (!it) active = false
                true
            },
            windows = { true },
            windowsOwnerVerified = { true },
            windowsExternalProbe = { if (active) setOf(route) else emptySet() },
        )
        val initial = handover.start(false, true) { DesktopEngineStartOutcome.Started }
            as DesktopEngineStartOutcome.Failed
        assertEquals("ROUTE_CONFLICT", initial.errorCode)
        val prompt = checkNotNull(desktopRouteConflictPrompt("WARP", initial))
        assertTrue(prompt.copy(observedRoute = route, observedRouteCount = 1).canAutomaticallyHandover)
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, true) { DesktopEngineStartOutcome.Started },
        )
        assertEquals(listOf(false), commands)
    }

    @Test
    fun `verified Karing owner replacement between prompt and retry is not disconnected`() = runBlocking {
        val original = DesktopVpnRouteOwner("Karing", "Karing Tunnel", 12)
        val replacement = original.copy(displayName = "Unverified Tunnel")
        var current = original
        var commands = 0
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { setOf(current) },
            send = {
                commands++
                true
            },
            windows = { true },
            windowsOwnerVerified = { current == original },
            windowsExternalProbe = { setOf(current) },
        )
        val initial = handover.start(false, true) { DesktopEngineStartOutcome.Started }
            as DesktopEngineStartOutcome.Failed
        assertEquals("ROUTE_CONFLICT", initial.errorCode)
        current = replacement
        val retry = handover.start(true, true) { error("Replacement owner must not start") }
        assertTrue(retry is DesktopEngineStartOutcome.Failed)
        assertEquals(0, commands)
    }

    @Test
    fun `RAS owner remains a manual conflict on initial attempt and retry`() = runBlocking {
        val route = DesktopVpnRouteOwner("Native VPN", "WAN Miniport", 4)
        var active = true
        var commands = 0
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { if (active) setOf(route) else emptySet() },
            send = {
                commands++
                true
            },
            windows = { true },
            windowsExternalProbe = { if (active) setOf(route) else emptySet() },
        )
        val initial = handover.start(false, true) { error("Active RAS must block startup") }
            as DesktopEngineStartOutcome.Failed
        val prompt = checkNotNull(desktopRouteConflictPrompt("WARP", initial))
            .copy(observedRoute = route, observedRouteCount = 1)
        assertFalse(prompt.canAutomaticallyHandover)
        val retry = handover.start(false, true) { error("Active RAS must still block startup") }
        assertTrue(retry is DesktopEngineStartOutcome.Failed)
        assertEquals("ROUTE_CONFLICT", (retry as DesktopEngineStartOutcome.Failed).errorCode)
        assertEquals(0, commands)
        active = false
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(false, true) { DesktopEngineStartOutcome.Started },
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
