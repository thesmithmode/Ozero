package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsRouteConfiguratorPermittedEgressTest {
    @Test
    fun `verified permitted bridge identity is handed to the guarded route lease`() {
        val backend = FakeBackend(
            bridgeAdapters = mapOf("ozero-bridge" to "BRIDGE|12|ozero-bridge|Up|False"),
        )
        val guardRequests = mutableListOf<WindowsEgressGuardRequest>()
        val configurator = configurator(backend, guardRequests)

        val lease = configurator.activate(plan(listOf("ozero-bridge")))

        assertEquals(listOf(12), guardRequests.single().permittedEgressInterfaceIndices)
        assertEquals(
            listOf("203.0.113.8/32", "0.0.0.0/0"),
            backend.added.map { it.destinationPrefix },
        )
        lease.close()
        assertEquals(backend.added.map { it.destinationPrefix }.reversed(), backend.removed)
    }

    @Test
    fun `two permitted aliases resolving to one adapter fail before route mutation`() {
        val backend = FakeBackend(
            bridgeAdapters = mapOf(
                "ozero-bridge-a" to "BRIDGE|12|ozero-bridge-a|Up|False",
                "ozero-bridge-b" to "BRIDGE|12|ozero-bridge-b|Up|False",
            ),
        )
        val guardRequests = mutableListOf<WindowsEgressGuardRequest>()
        val configurator = configurator(backend, guardRequests)

        assertThrows(IllegalArgumentException::class.java) {
            configurator.activate(plan(listOf("ozero-bridge-a", "ozero-bridge-b")))
        }

        assertTrue(backend.added.isEmpty())
        assertTrue(backend.removed.isEmpty())
        assertTrue(guardRequests.isEmpty())
    }

    private fun configurator(
        backend: FakeBackend,
        guardRequests: MutableList<WindowsEgressGuardRequest>,
    ) = WindowsRouteConfigurator(
        isWindows = { true },
        backendFactory = { backend },
        recoverOrphanedGuard = {},
        acquireEgressGuard = { request ->
            guardRequests += request
            AutoCloseable { }
        },
    )

    private fun plan(permitted: List<String>) = RoutePlan(
        interfaceName = "ozero-egress",
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("203.0.113.8/32"),
        permittedEgressInterfaces = permitted,
    )

    private class FakeBackend(
        private val bridgeAdapters: Map<String, String>,
    ) : WindowsRouteBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        val added = mutableListOf<RouteEntry>()
        val removed = mutableListOf<String>()

        override fun findRoute(interfaceName: String, address: String) =
            UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true)

        override fun findBridgeAdapter(interfaceName: String) = bridgeAdapters[interfaceName].orEmpty()

        override fun existingRoutes(prefix: String) = emptyList<RouteEntry>()

        override fun addRoute(entry: RouteEntry) {
            added += entry
        }

        override fun removeRoute(entry: RouteEntry) {
            removed += entry.destinationPrefix
        }

        override fun snapshot(interfaceIndex: Int) = WindowsDnsSnapshot(emptyList(), emptyList())

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) = Unit
    }
}
