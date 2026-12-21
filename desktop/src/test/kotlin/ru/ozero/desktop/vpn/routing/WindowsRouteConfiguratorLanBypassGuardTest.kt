package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsRouteConfiguratorLanBypassGuardTest {
    @Test
    fun `IPv4 only LAN bypass protects public IPv6 even when tunnel plan has no IPv6 routes`() {
        val events = mutableListOf<String>()
        val plan = RoutePlan(
            interfaceName = "ozero-lan",
            fwmark = null,
            tunnelRoutes = DesktopLanRoutePolicy.tunnelRoutes(includeIpv6 = false),
            bypassRoutes = listOf("198.51.100.8/32"),
            bypassLan = true,
        )
        val backend = LanBypassBackend(events)
        val guardRequests = mutableListOf<WindowsEgressGuardRequest>()
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { backend },
            recoverOrphanedGuard = {},
            acquireEgressGuard = { request ->
                guardRequests += request
                events += "guard-open"
                AutoCloseable { events += "guard-close" }
            },
        )

        val lease = configurator.activate(plan)
        val guardRequest = guardRequests.single()

        assertTrue("2000::/3" in guardRequest.protectedNetworks)
        assertEquals(plan.tunnelRoutes + "2000::/3", guardRequest.protectedNetworks)
        assertEquals(plan.tunnelRoutes.size + plan.bypassRoutes.size, guardRequest.ownedRoutes.size)
        lease.close()
        assertEquals("guard-close", events.last())
        assertEquals(guardRequest.ownedRoutes.size, events.count { it.startsWith("route-remove:") })
    }

    private class LanBypassBackend(private val events: MutableList<String>) : WindowsRouteBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        private val installed = mutableSetOf<RouteEntry>()

        override fun findRoute(interfaceName: String, address: String): UpstreamRoute = UpstreamRoute(
            tunnelIfIndex = 7,
            interfaceIndex = 2,
            nextHop = if (':' in address) "2001:db8::1" else "192.0.2.1",
            selectedPrefix = if (':' in address) "::/0" else "0.0.0.0/0",
            hardwareInterface = true,
        )

        override fun findBridgeAdapter(interfaceName: String): String = error("No bridge egress interface is planned")

        override fun existingRoutes(prefix: String): List<RouteEntry> = emptyList()

        override fun addRoute(entry: RouteEntry) {
            events += "route-add:${entry.destinationPrefix}"
            installed += entry
        }

        override fun removeRoute(entry: RouteEntry) {
            events += "route-remove:${entry.destinationPrefix}"
            installed -= entry
        }

        override fun snapshot(interfaceIndex: Int) = WindowsDnsSnapshot(emptyList(), emptyList())

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) = Unit
    }
}
