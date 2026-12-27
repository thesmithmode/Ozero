package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsRouteLeasePartialRemovalRetryTest {
    @Test
    fun `guard close retry does not remove routes a second time`() {
        val backend = StrictRemovalBackend(failTunnelRouteRemoval = false)
        var guardCloseCount = 0
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { backend },
            recoverOrphanedGuard = {},
            acquireEgressGuard = {
                AutoCloseable {
                    guardCloseCount++
                    if (guardCloseCount == 1) error("guard cleanup failed")
                }
            },
        )
        val lease = configurator.activate(
            RoutePlan(
                interfaceName = "ozero-test",
                fwmark = null,
                tunnelRoutes = listOf("0.0.0.0/0"),
                bypassRoutes = listOf("203.0.113.8/32"),
            ),
        )

        assertThrows(IllegalStateException::class.java) { lease.close() }
        val removed = backend.removeCalls.toList()
        assertTrue(backend.installedPrefixes.isEmpty())
        lease.close()
        lease.close()
        assertEquals(removed, backend.removeCalls)
        assertEquals(2, guardCloseCount)
    }

    @Test
    fun `successful route removals are not repeated when a later lease cleanup retries`() {
        val backend = StrictRemovalBackend()
        var guardCloseCount = 0
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { backend },
            recoverOrphanedGuard = {},
            acquireEgressGuard = { AutoCloseable { guardCloseCount++ } },
        )
        val plan = RoutePlan(
            interfaceName = "ozero-test",
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("203.0.113.8/32"),
        )
        val lease = configurator.activate(plan)

        assertThrows(RouteConfigurationException::class.java) { lease.close() }
        assertEquals(setOf("203.0.113.8/32"), backend.removedPrefixes)
        assertEquals(0, guardCloseCount)

        lease.close()
        lease.close()

        assertEquals(setOf("203.0.113.8/32", "0.0.0.0/0"), backend.removedPrefixes)
        assertEquals(1, backend.removeCalls.count { it == "203.0.113.8/32" })
        assertEquals(2, backend.removeCalls.count { it == "0.0.0.0/0" })
        assertEquals(1, guardCloseCount)
        assertTrue(backend.installedPrefixes.isEmpty())
    }

    @Test
    fun `transfer holds protection before removing routes and retries incomplete cleanup`() {
        val backend = StrictRemovalBackend()
        val events = mutableListOf<String>()
        val guard = object : WindowsTransferableEgressGuard {
            override fun hold() {
                events += "hold"
            }
            override fun stage(request: WindowsEgressGuardRequest) {
                events += "stage"
            }
            override fun resume(request: WindowsEgressGuardRequest) {
                events += "resume"
            }
            override fun close() {
                events += "close"
            }
        }
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { backend },
            recoverOrphanedGuard = {},
            acquireEgressGuard = { guard },
        )
        val lease = configurator.activate(
            RoutePlan(
                interfaceName = "ozero-test", fwmark = null,
                tunnelRoutes = listOf("0.0.0.0/0"), bypassRoutes = listOf("203.0.113.8/32"),
            ),
        ) as WindowsTransferableRouteLease

        assertThrows(RouteConfigurationException::class.java) { lease.transferGuard() }
        assertEquals(listOf("hold"), events)
        assertEquals(setOf("203.0.113.8/32"), backend.removedPrefixes)
        assertTrue(lease.transferGuard() === guard)
        assertEquals(listOf("hold"), events)
        assertTrue(backend.installedPrefixes.isEmpty())
        guard.close()
        assertEquals(listOf("hold", "close"), events)
    }

    @Test
    fun `failed successor activation retains held guard while rolling back routes`() {
        val backend = StrictRemovalBackend(failTunnelRouteRemoval = false, failTunnelRouteAdd = true)
        val events = mutableListOf<String>()
        val guard = object : WindowsTransferableEgressGuard {
            override fun hold() {
                assertEquals(setOf("203.0.113.8/32"), backend.installedPrefixes)
                events += "hold"
            }
            override fun stage(request: WindowsEgressGuardRequest) {
                events += "stage"
            }
            override fun resume(request: WindowsEgressGuardRequest) {
                events += "resume"
            }
            override fun close() {
                events += "close"
            }
        }
        val configurator = WindowsRouteConfigurator(
            isWindows = { true }, backendFactory = { backend }, recoverOrphanedGuard = {},
            acquireEgressGuard = { error("must reuse the existing guard") },
        )
        val plan = RoutePlan(
            interfaceName = "ozero-test", fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"), bypassRoutes = listOf("203.0.113.8/32"),
        )

        assertThrows(RouteConfigurationException::class.java) { configurator.activateUnderGuard(plan, guard) }
        assertEquals(listOf("stage"), events)
        assertTrue(backend.installedPrefixes.isEmpty())
    }

    @Test
    fun `successor records ownership before routes and resumes only after routes are installed`() {
        val backend = StrictRemovalBackend(failTunnelRouteRemoval = false)
        val events = mutableListOf<String>()
        val guard = object : WindowsTransferableEgressGuard {
            override fun hold() {
                events += "hold"
            }
            override fun stage(request: WindowsEgressGuardRequest) {
                assertTrue(backend.installedPrefixes.isEmpty())
                assertEquals(
                    setOf("203.0.113.8/32", "0.0.0.0/0"),
                    request.ownedRoutes.map { it.destinationPrefix }.toSet(),
                )
                events += "stage"
            }
            override fun resume(request: WindowsEgressGuardRequest) {
                assertEquals(setOf("203.0.113.8/32", "0.0.0.0/0"), backend.installedPrefixes)
                events += "resume"
            }
            override fun close() {
                events += "close"
            }
        }
        val configurator = WindowsRouteConfigurator(
            isWindows = { true }, backendFactory = { backend }, recoverOrphanedGuard = {},
            acquireEgressGuard = { error("must reuse the existing guard") },
        )
        val plan = RoutePlan(
            interfaceName = "ozero-test", fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"), bypassRoutes = listOf("203.0.113.8/32"),
        )

        val lease = configurator.activateUnderGuard(plan, guard)
        assertEquals(listOf("stage", "resume"), events)
        lease.close()
    }

    private class StrictRemovalBackend(
        private var failTunnelRouteRemoval: Boolean = true,
        private val failTunnelRouteAdd: Boolean = false,
    ) : WindowsRouteBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        val installedPrefixes = mutableSetOf<String>()
        val removedPrefixes = mutableSetOf<String>()
        val removeCalls = mutableListOf<String>()

        override fun findRoute(interfaceName: String, address: String) =
            UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true)

        override fun findBridgeAdapter(interfaceName: String): String = error("not used")
        override fun existingRoutes(prefix: String): List<RouteEntry> = emptyList()
        override fun addRoute(entry: RouteEntry) {
            if (entry.destinationPrefix == "0.0.0.0/0" && failTunnelRouteAdd) error("route add failed")
            installedPrefixes += entry.destinationPrefix
        }

        override fun removeRoute(entry: RouteEntry) {
            val prefix = entry.destinationPrefix
            removeCalls += prefix
            if (prefix == "0.0.0.0/0" && failTunnelRouteRemoval) {
                failTunnelRouteRemoval = false
                throw IllegalStateException("temporary tunnel route cleanup failure")
            }
            check(installedPrefixes.remove(prefix)) { "Route $prefix was already removed" }
            removedPrefixes += prefix
        }

        override fun snapshot(interfaceIndex: Int) = WindowsDnsSnapshot(emptyList(), emptyList())
        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) = Unit
    }
}
