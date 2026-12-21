package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsRouteConfiguratorGuardRollbackTest {
    @Test
    fun `uncertain route add and later guard close failures retain cleanup until retry completes`() {
        val events = mutableListOf<String>()
        val backend = RollbackBackend(events)
        var guardCloseAttempts = 0
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { backend },
            recoverOrphanedGuard = {},
            acquireEgressGuard = {
                events += "guard-open"
                AutoCloseable {
                    guardCloseAttempts++
                    events += "guard-close-$guardCloseAttempts"
                    if (guardCloseAttempts == 1) error("transient WFP cleanup failure")
                }
            },
        )

        val failure = assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(
                RoutePlan(
                    interfaceName = "ozero-recovery",
                    fwmark = null,
                    tunnelRoutes = listOf("0.0.0.0/0"),
                    bypassRoutes = listOf("203.0.113.8/32"),
                ),
            )
        }
        val cleanup = checkNotNull(failure.pendingCleanup)

        var completed = false
        try {
            assertTrue(failure.message.orEmpty().contains("rollback is incomplete"))
            assertEquals(
                listOf(
                    "guard-open",
                    "route-add:203.0.113.8/32",
                    "route-add:0.0.0.0/0",
                    "route-remove:0.0.0.0/0",
                    "route-remove:203.0.113.8/32",
                ),
                events,
            )
            assertTrue(backend.installed.contains("0.0.0.0/0"))
            assertFalse(events.any { it.startsWith("guard-close-") })

            assertThrows(IllegalStateException::class.java) { cleanup.close() }
            assertTrue(backend.installed.isEmpty())
            assertEquals("guard-close-1", events.last())

            cleanup.close()

            assertEquals("guard-close-2", events.last())
            assertFalse(backend.installed.isNotEmpty())
            assertEquals(2, guardCloseAttempts)
            completed = true
        } finally {
            if (!completed) {
                runCatching(cleanup::close)
                runCatching(cleanup::close)
            }
        }
    }

    private class RollbackBackend(private val events: MutableList<String>) : WindowsRouteBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        val installed = mutableListOf<String>()
        private var addResponseLost = true
        private var removeFailureAvailable = true

        override fun findRoute(interfaceName: String, address: String) =
            UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true)

        override fun findBridgeAdapter(interfaceName: String): String = error("not used")

        override fun existingRoutes(prefix: String): List<RouteEntry> = emptyList()

        override fun addRoute(entry: RouteEntry) {
            events += "route-add:${entry.destinationPrefix}"
            installed += entry.destinationPrefix
            if (entry.destinationPrefix == "0.0.0.0/0" && addResponseLost) {
                addResponseLost = false
                throw RouteConfigurationException("route command response was lost after applying the route")
            }
        }

        override fun removeRoute(entry: RouteEntry) {
            events += "route-remove:${entry.destinationPrefix}"
            if (entry.destinationPrefix == "0.0.0.0/0" && removeFailureAvailable) {
                removeFailureAvailable = false
                throw RouteConfigurationException("transient tunnel route cleanup failure")
            }
            installed.remove(entry.destinationPrefix)
        }

        override fun snapshot(interfaceIndex: Int) = WindowsDnsSnapshot(emptyList(), emptyList())

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) = Unit
    }
}
