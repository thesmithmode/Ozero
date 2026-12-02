package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsRouteConfiguratorLifecycleTest {
    @Test
    fun `lease removes only its owned routes in reverse order and closes idempotently`() {
        val backend = FakeBackend()
        val configurator = configurator(backend)

        val lease = configurator.activate(plan())
        lease.close()
        lease.close()

        assertEquals(listOf("203.0.113.8/32", "198.18.0.0/15"), backend.added.map { it.destinationPrefix })
        assertEquals(listOf("198.18.0.0/15", "203.0.113.8/32"), backend.removed.map { it.destinationPrefix })
        assertEquals(2, backend.removed.size)
    }

    @Test
    fun `failed activation retains incomplete rollback in a retryable cleanup lease`() {
        val backend = FakeBackend(
            failAddPrefix = "198.18.0.0/15",
            failRemoveOnceFor = "203.0.113.8/32",
        )
        val configurator = configurator(backend)

        val failure = assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(plan())
        }
        val cleanup = failure.pendingCleanup

        assertTrue(failure.message.orEmpty().contains("rollback is incomplete"))
        assertTrue(cleanup != null)
        assertEquals(
            listOf("198.18.0.0/15", "203.0.113.8/32"),
            backend.removed.map { it.destinationPrefix },
        )

        cleanup!!.close()

        assertEquals("203.0.113.8/32", backend.removed.last().destinationPrefix)
        assertFalse(backend.removeFailuresRemain())
    }

    @Test
    fun `conflicting preexisting route aborts before any owned route is installed`() {
        val backend = FakeBackend(existing = listOf(RouteEntry("198.18.0.0/15", 99, "0.0.0.0", 10)))
        val configurator = configurator(backend)

        assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(plan())
        }

        assertTrue(backend.added.isEmpty())
        assertTrue(backend.removed.isEmpty())
    }

    @Test
    fun `non-Windows invocation fails before opening the route backend`() {
        var backendOpened = false
        val configurator = WindowsRouteConfigurator(
            isWindows = { false },
            backendFactory = {
                backendOpened = true
                FakeBackend()
            },
            recoverOrphanedGuard = {},
        )

        assertThrows(IllegalArgumentException::class.java) {
            configurator.activate(plan())
        }

        assertFalse(backendOpened)
    }

    @Test
    fun `matching preexisting bypass route is preserved when the tunnel lease closes`() {
        val backend = FakeBackend(
            existing = listOf(RouteEntry("203.0.113.8/32", 2, "192.0.2.1", 40)),
        )
        val configurator = configurator(backend)

        configurator.activate(plan()).close()

        assertEquals(listOf("198.18.0.0/15"), backend.added.map { it.destinationPrefix })
        assertEquals(listOf("198.18.0.0/15"), backend.removed.map { it.destinationPrefix })
    }

    @Test
    fun `bypass route is rejected if its selected upstream is the tunnel interface`() {
        val backend = FakeBackend(upstream = UpstreamRoute(7, 7, "192.0.2.1", "0.0.0.0/0", true))
        val configurator = configurator(backend)

        assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(plan())
        }

        assertTrue(backend.added.isEmpty())
        assertTrue(backend.removed.isEmpty())
    }

    private fun configurator(backend: FakeBackend) = WindowsRouteConfigurator(
        isWindows = { true },
        backendFactory = { backend },
        recoverOrphanedGuard = {},
    )

    private fun plan() = RoutePlan(
        interfaceName = "ozero-test",
        fwmark = null,
        tunnelRoutes = listOf("198.18.0.0/15"),
        bypassRoutes = listOf("203.0.113.8/32"),
    )

    private class FakeBackend(
        private val existing: List<RouteEntry> = emptyList(),
        private val upstream: UpstreamRoute = UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true),
        private val failAddPrefix: String? = null,
        private val failRemoveOnceFor: String? = null,
    ) : WindowsRouteBackend {
        val added = mutableListOf<RouteEntry>()
        val removed = mutableListOf<RouteEntry>()
        private var removeFailureAvailable = failRemoveOnceFor != null

        override fun findRoute(interfaceName: String, address: String): UpstreamRoute = upstream

        override fun findBridgeAdapter(interfaceName: String) = ""

        override fun existingRoutes(prefix: String) = existing.filter { it.destinationPrefix == prefix }

        override fun addRoute(entry: RouteEntry) {
            if (entry.destinationPrefix == failAddPrefix) {
                throw RouteConfigurationException("simulated route installation failure")
            }
            added += entry
        }

        override fun removeRoute(entry: RouteEntry) {
            removed += entry
            if (entry.destinationPrefix == failRemoveOnceFor && removeFailureAvailable) {
                removeFailureAvailable = false
                throw RouteConfigurationException("simulated rollback removal failure")
            }
        }

        override fun snapshot(interfaceIndex: Int) = WindowsDnsSnapshot(emptyList(), emptyList())

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) = Unit

        fun removeFailuresRemain() = removeFailureAvailable
    }
}
