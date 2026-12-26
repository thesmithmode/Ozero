package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsPacketBrokerLeaseTest {
    private val caller = WindowsPipeCaller("S-1-5-21-100", 1, 123, true)
    private val packetId = UUID.randomUUID()
    private val routeId = UUID.randomUUID()

    @Test
    fun `packet protocol round trips only fixed kinds and rejects unrecognized or trailing data`() {
        for (kind in WindowsPacketTunnelKind.entries) {
            val request = WindowsNetworkBrokerProtocol.Request.StartPacket(UUID.randomUUID(), packetId, kind)
            val encoded = WindowsNetworkBrokerProtocol.encode(request)
            assertEquals(request, WindowsNetworkBrokerProtocol.decodeRequest(encoded))
            val invalid = encoded.copyOf().apply { this[lastIndex] = 99 }
            assertThrows(IllegalArgumentException::class.java) { WindowsNetworkBrokerProtocol.decodeRequest(invalid) }
            assertThrows(IllegalArgumentException::class.java) {
                WindowsNetworkBrokerProtocol.decodeRequest(encoded + byteArrayOf(0))
            }
        }
        val stop = WindowsNetworkBrokerProtocol.Request.StopPacket(UUID.randomUUID(), packetId)
        assertEquals(stop, WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.encode(stop)))
    }

    @Test
    fun `dependent routes stop before owned packet tunnel and foreign caller is rejected`() {
        val fixture = Fixture()
        val service = fixture.service
        service.startPacket(caller, packetId, WindowsPacketTunnelKind.URNETWORK)
        assertThrows(IllegalArgumentException::class.java) {
            service.start(caller.copy(processId = 124), routeId, plan())
        }
        service.start(caller, routeId, plan())
        assertThrows(IllegalStateException::class.java) { service.stopPacket(caller, packetId) }
        service.stop(caller, routeId)
        service.stopPacket(caller, packetId)
        assertEquals(listOf("packet-start", "route-start", "route-stop", "packet-stop"), fixture.events)
    }

    @Test
    fun `disconnected owner stays retired until dependent route cleanup can be retried`() {
        val fixture = Fixture()
        val service = fixture.service
        service.startPacket(caller, packetId, WindowsPacketTunnelKind.FPTN)
        service.start(caller, routeId, plan())
        fixture.failRouteClose = true
        assertThrows(IllegalStateException::class.java) { service.releaseAfterPipeDisconnect(caller) }
        assertThrows(IllegalArgumentException::class.java) { fixture.registry.requireOwner(caller, packetId) }
        assertEquals(listOf("packet-start", "route-start", "route-stop"), fixture.events)
        fixture.failRouteClose = false
        service.retryDisconnectedOwnerCleanup()
        assertEquals(listOf("packet-start", "route-start", "route-stop", "route-stop", "packet-stop"), fixture.events)
        service.startPacket(caller, UUID.randomUUID(), WindowsPacketTunnelKind.FPTN)
        service.stopForServiceShutdown()
    }

    private fun plan() = RoutePlan(
        interfaceName = "ozero-fptn",
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    private class Fixture {
        val events = mutableListOf<String>()
        var failRouteClose = false
        val registry = WindowsPacketLeaseRegistry { _, _, _ ->
            events += "packet-start"
            AutoCloseable { events += "packet-stop" }
        }
        private val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        }
        private val routes = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                events += "route-start"
                return AutoCloseable {
                    events += "route-stop"
                    check(!failRouteClose) { "route busy" }
                }
            }
        }
        val service = WindowsNetworkLeaseService(routes, journal, packetRegistry = registry)
    }
}
