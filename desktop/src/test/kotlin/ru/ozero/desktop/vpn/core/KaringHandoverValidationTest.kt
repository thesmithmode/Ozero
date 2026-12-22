package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner

class KaringHandoverValidationTest {
    private val route = DesktopVpnRouteOwner("tun0", "Karing")

    @Test
    fun `Linux rejects invalid setup before disconnecting verified Karing`() = runBlocking {
        val events = mutableListOf<String>()
        val handover = KaringHandover(
            linuxPreflight = {
                events += "verify"
                route
            },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(
            true, true,
            validateBeforeHandover = {
                events += "validate"
                "invalid setup"
            },
        ) { error("Unexpected startup") }
        assertEquals(DesktopEngineStartOutcome.Failed(true, "invalid setup"), result)
        assertEquals(listOf("verify", "validate"), events)
    }

    @Test
    fun `Windows validates verified owner before dispatching disconnect`() = runBlocking {
        val events = mutableListOf<String>()
        val handover = KaringHandover(
            linuxPreflight = null,
            snapshot = { setOf(DesktopVpnRouteOwner("karing", "Karing")) },
            send = { error("Unexpected command") },
            windows = { true },
            windowsOwnerVerified = { true },
        )
        val result = handover.start(
            true, true,
            validateBeforeHandover = {
                events += "validate"
                "invalid setup"
            },
        ) { error("Unexpected startup") }
        assertEquals(DesktopEngineStartOutcome.Failed(true, "invalid setup"), result)
        assertEquals(listOf("validate"), events)
    }

    @Test
    fun `owner replaced during setup validation is never disconnected`() = runBlocking {
        var owner = route
        val handover = KaringHandover(
            linuxPreflight = { owner },
            snapshot = { setOf(owner) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(
            true, true,
            validateBeforeHandover = {
                owner = DesktopVpnRouteOwner("tun1", "Other")
                null
            },
        ) { error("Unexpected startup") }
        assertEquals("tun0", (result as DesktopEngineStartOutcome.Failed).conflictInterface)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `cancellation during setup validation prevents dispatch`() = runBlocking {
        var cancelled = false
        val handover = KaringHandover(
            linuxPreflight = { route },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val result = handover.start(
            true, true,
            isCancelled = { cancelled },
            validateBeforeHandover = {
                cancelled = true
                null
            },
        ) { error("Unexpected startup") }
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
    }

    @Test
    fun `ordinary startup and foreign conflicts do not validate or disconnect Karing`() = runBlocking {
        val handover = KaringHandover(
            snapshot = { setOf(DesktopVpnRouteOwner("tun0", "Office")) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val conflict = DesktopEngineStartOutcome.Failed(
            true, "conflict", "ROUTE_CONFLICT", "tun0", "Office",
        )
        assertEquals(
            DesktopEngineStartOutcome.Started,
            handover.start(true, true, validateBeforeHandover = { error("Unexpected validation") }) {
                DesktopEngineStartOutcome.Started
            },
        )
        assertEquals(
            conflict,
            handover.start(true, true, validateBeforeHandover = { error("Unexpected validation") }) { conflict },
        )
    }
}
