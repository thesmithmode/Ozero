package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsRouteConfiguratorIpv6LifecycleTest {
    @Test
    fun `IPv6 upstream drift after route installation rolls back routes before releasing the guard`() {
        val events = mutableListOf<String>()
        val backend = Ipv6Backend(
            events,
            verificationRoute = UpstreamRoute(7, 3, "2001:db8::2", "::/0", true),
        )
        val guardRequests = mutableListOf<WindowsEgressGuardRequest>()
        val configurator = configurator(backend, events, guardRequests)

        val failure = assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(plan())
        }

        assertEquals(
            "Could not prove bypass endpoint 2001:db8:ffff::8 still uses its upstream route",
            failure.message,
        )
        assertEquals(routeRollbackEvents(plan()), events)
        assertEquals("::", backend.added.single { it.destinationPrefix == "2000::/3" }.nextHop)
        assertEquals(plan().tunnelRoutes, guardRequests.single().protectedNetworks)
        assertFalse(backend.installed.isNotEmpty())
    }

    @Test
    fun `IPv6 upstream verification rejects tunnel selection changed peers and nonphysical interfaces`() {
        val invalidSelections = listOf(
            UpstreamRoute(7, 7, "2001:db8::1", "::/0", true),
            UpstreamRoute(7, 2, "2001:db8::2", "::/0", true),
            UpstreamRoute(7, 2, "2001:db8::1", "::/0", false),
        )

        invalidSelections.forEach { selected ->
            val events = mutableListOf<String>()
            val backend = Ipv6Backend(events, verificationRoute = selected)
            val configurator = configurator(backend, events)

            val failure = assertThrows(RouteConfigurationException::class.java) {
                configurator.activate(plan())
            }

            assertTrue(failure.message.orEmpty().contains("Could not prove bypass endpoint"))
            assertEquals("guard-close", events.last())
            assertFalse(backend.installed.isNotEmpty())
        }
    }

    @Test
    fun `IPv6 route rollback retains guard until failed route cleanup can be retried`() {
        val events = mutableListOf<String>()
        val backend = Ipv6Backend(
            events,
            verificationRoute = UpstreamRoute(7, 3, "2001:db8::2", "::/0", true),
            failRemovalOnceFor = "2001:db8:ffff::8/128",
        )
        val configurator = configurator(backend, events)

        val failure = assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(plan())
        }
        val cleanup = checkNotNull(failure.pendingCleanup)

        assertEquals(routeRollbackEvents(plan(), retryFailedRemoval = true).dropLast(2), events)
        assertFalse("guard-close" in events)

        cleanup.close()

        assertEquals(routeRollbackEvents(plan(), retryFailedRemoval = true), events)
        assertFalse(backend.installed.isNotEmpty())
    }

    private fun configurator(
        backend: Ipv6Backend,
        events: MutableList<String>,
        guardRequests: MutableList<WindowsEgressGuardRequest> = mutableListOf(),
    ) = WindowsRouteConfigurator(
        isWindows = { true },
        backendFactory = { backend },
        recoverOrphanedGuard = {},
        acquireEgressGuard = {
            guardRequests += it
            events += "guard-open"
            AutoCloseable { events += "guard-close" }
        },
    )

    private fun plan() = RoutePlan(
        interfaceName = "ozero-ipv6",
        fwmark = null,
        tunnelRoutes = DesktopLanRoutePolicy.tunnelRoutes(includeIpv6 = true),
        bypassRoutes = listOf("2001:db8:ffff::8/128"),
        bypassLan = true,
    )

    private fun routeRollbackEvents(plan: RoutePlan, retryFailedRemoval: Boolean = false): List<String> {
        val bypassRoute = plan.bypassRoutes.single()
        val addEvents = listOf("route-add:$bypassRoute") + plan.tunnelRoutes.map { "route-add:$it" }
        val removeEvents = plan.tunnelRoutes.asReversed().map { "route-remove:$it" } +
            listOf("route-remove:$bypassRoute")
        return listOf("guard-open") + addEvents + removeEvents +
            (if (retryFailedRemoval) listOf("route-remove:$bypassRoute") else emptyList()) +
            listOf("guard-close")
    }

    private class Ipv6Backend(
        private val events: MutableList<String>,
        private val verificationRoute: UpstreamRoute? = null,
        private val failRemovalOnceFor: String? = null,
    ) : WindowsRouteBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        val installed = mutableListOf<RouteEntry>()
        val added = mutableListOf<RouteEntry>()
        private var endpointLookups = 0
        private var removalFailureAvailable = failRemovalOnceFor != null

        override fun findRoute(interfaceName: String, address: String): UpstreamRoute {
            if (address == "2001:db8:ffff::8") {
                endpointLookups++
                if (endpointLookups > 1) verificationRoute?.let { return it }
            }
            return UpstreamRoute(7, 2, "2001:db8::1", "::/0", true)
        }

        override fun findBridgeAdapter(interfaceName: String): String = error("not used")

        override fun existingRoutes(prefix: String): List<RouteEntry> = emptyList()

        override fun addRoute(entry: RouteEntry) {
            events += "route-add:${entry.destinationPrefix}"
            added += entry
            installed += entry
        }

        override fun removeRoute(entry: RouteEntry) {
            events += "route-remove:${entry.destinationPrefix}"
            if (entry.destinationPrefix == failRemovalOnceFor && removalFailureAvailable) {
                removalFailureAvailable = false
                error("simulated transient IPv6 route removal failure")
            }
            installed.remove(entry)
        }

        override fun snapshot(interfaceIndex: Int) = WindowsDnsSnapshot(emptyList(), emptyList())

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) = Unit
    }
}
