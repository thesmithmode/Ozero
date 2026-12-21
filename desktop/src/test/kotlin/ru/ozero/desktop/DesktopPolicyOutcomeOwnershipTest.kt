package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

class DesktopPolicyOutcomeOwnershipTest {
    @Test
    fun `accepted and cancelled starts leave resource ownership with runtime`() {
        val resource = AutoCloseable { error("Runtime owns this resource") }
        val started = DesktopProxyConnection.StartOutcome.Started.toPolicyOutcome(listOf(resource), "cleanup")
        val cancelled = DesktopProxyConnection.StartOutcome.Cancelled.toPolicyOutcome(listOf(resource), "cleanup")
        assertEquals(DesktopEngineStartOutcome.Started, started)
        assertEquals(DesktopEngineStartOutcome.Cancelled, cancelled)
    }

    @Test
    fun `rejection closes unused resources in reverse order even when one fails`() {
        val closed = mutableListOf<Int>()
        val resources = listOf(
            AutoCloseable { closed += 1 },
            AutoCloseable {
                closed += 2
                error("cleanup refused")
            },
            AutoCloseable { closed += 3 },
        )
        val result = DesktopProxyConnection.StartOutcome.Rejected.toPolicyOutcome(resources, "retry cleanup")
        assertEquals(DesktopEngineStartOutcome.Failed(false, "retry cleanup"), result)
        assertEquals(listOf(3, 2, 1), closed)
        assertEquals(
            DesktopEngineStartOutcome.Rejected,
            DesktopProxyConnection.StartOutcome.Rejected.toPolicyOutcome(emptyList(), "cleanup"),
        )
    }

    @Test
    fun `failed startup preserves nested conflict details and runtime cleanup state`() {
        val conflict = LinuxHelperBrokerException(
            "route conflict",
            errorCode = "ROUTE_CONFLICT",
            conflictInterface = "tun0",
            conflictOwner = "Office",
            handoverManager = "network-manager",
        )
        val resource = AutoCloseable { error("Runtime retains this resource") }
        val failed = DesktopProxyConnection.StartOutcome.Failed("conflict", false, IllegalStateException(conflict))
        assertEquals(
            DesktopEngineStartOutcome.Failed(false, "conflict", "ROUTE_CONFLICT", "tun0", "Office", "network-manager"),
            failed.toPolicyOutcome(listOf(resource), "cleanup"),
        )
        assertEquals(
            DesktopEngineStartOutcome.Failed(true, "failed"),
            DesktopProxyConnection.StartOutcome.Failed("failed", true).toPolicyOutcome(emptyList(), "cleanup"),
        )
    }
}
