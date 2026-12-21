package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection.StartOutcome
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

internal class PolicyTargetResourceOwnershipTest {
    @Test
    fun `only rejection closes unused targets and closes all of them in reverse order`() {
        val events = mutableListOf<String>()
        val first = AutoCloseable { events += "first" }
        val second = AutoCloseable {
            events += "second"
            throw IOException("close failed")
        }
        val third = AutoCloseable { events += "third" }
        val resources = listOf(first, second, third)
        assertSame(DesktopEngineStartOutcome.Started, StartOutcome.Started.toPolicyOutcome(resources, "cleanup"))
        assertSame(DesktopEngineStartOutcome.Cancelled, StartOutcome.Cancelled.toPolicyOutcome(resources, "cleanup"))
        assertEquals(
            DesktopEngineStartOutcome.Failed(false, "startup"),
            StartOutcome.Failed("startup", false).toPolicyOutcome(resources, "cleanup"),
        )
        assertTrue(events.isEmpty())
        assertEquals(
            DesktopEngineStartOutcome.Failed(false, "cleanup"),
            StartOutcome.Rejected.toPolicyOutcome(resources, "cleanup"),
        )
        assertEquals(listOf("third", "second", "first"), events)
    }

    @Test
    fun `rejection with no failing resources remains a rejection`() {
        var closed = false
        assertSame(
            DesktopEngineStartOutcome.Rejected,
            StartOutcome.Rejected.toPolicyOutcome(listOf(AutoCloseable { closed = true }), "cleanup"),
        )
        assertTrue(closed)
        assertTrue(closeUnusedResources(emptyList()))
    }

    @Test
    fun `failed startup retains nested helper conflict metadata without closing owned targets`() {
        var closed = false
        val resource = AutoCloseable { closed = true }
        val helperFailure = LinuxHelperBrokerException(
            message = "private diagnostics",
            errorCode = "ROUTE_CONFLICT",
            conflictInterface = "tun2",
            conflictOwner = "NetworkManager",
            handoverManager = "NetworkManager",
        )
        assertEquals(
            DesktopEngineStartOutcome.Failed(
                false, "route conflict", "ROUTE_CONFLICT", "tun2", "NetworkManager", "NetworkManager",
            ),
            StartOutcome.Failed("route conflict", false, IOException(helperFailure))
                .toPolicyOutcome(listOf(resource), "cleanup"),
        )
        assertFalse(closed)
    }
}
