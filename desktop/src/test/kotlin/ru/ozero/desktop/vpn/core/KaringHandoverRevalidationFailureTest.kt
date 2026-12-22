package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

class KaringHandoverRevalidationFailureTest {
    private val route = DesktopVpnRouteOwner("tun0", "Karing")

    @Test
    fun `authorization failure on revalidation never dispatches a disconnect`() = runBlocking {
        var checks = 0
        val handover = KaringHandover(
            linuxPreflight = {
                if (++checks == 1) {
                    route
                } else {
                    throw LinuxHelperBrokerException(
                        "denied",
                        errorCode = "POLKIT_CANCELLED",
                    )
                }
            },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val failure = handover.start(true, true) { error("Unexpected start") } as DesktopEngineStartOutcome.Failed
        assertEquals(2, checks)
        assertEquals("ROUTING_POLICY_UNVERIFIED", failure.errorCode)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
    }

    @Test
    fun `cancellation during revalidation propagates without dispatch`() {
        var checks = 0
        val handover = KaringHandover(
            linuxPreflight = {
                if (++checks == 1) route else throw CancellationException("cancelled")
            },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        assertThrows(CancellationException::class.java) {
            runBlocking { handover.start(true, true) { error("Unexpected start") } }
        }
        assertEquals(2, checks)
    }

    @Test
    fun `ambiguous routes after preflight do not disconnect either tunnel`() = runBlocking {
        var observations = 0
        var checks = 0
        val handover = KaringHandover(
            linuxPreflight = {
                checks++
                route
            },
            snapshot = {
                if (++observations == 1) setOf(route) else setOf(route, DesktopVpnRouteOwner("tun1", "Other"))
            },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val failure = handover.start(true, true) { error("Unexpected start") } as DesktopEngineStartOutcome.Failed
        assertEquals("ROUTE_CONFLICT", failure.errorCode)
        assertEquals("tun0", failure.conflictInterface)
        assertEquals(2, checks)
    }
}
