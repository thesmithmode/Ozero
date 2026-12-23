package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

class WindowsRouteSnapshotBoundaryTest {
    private val endpoint = "198.51.100.8/32"
    private val tunnel = "10.0.0.0/8"
    private val plan = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf(tunnel),
        bypassRoutes = listOf(endpoint),
    )
    private val backend = SnapshotBackend()
    private val configurator = WindowsRouteConfigurator(
        isWindows = { true },
        backendFactory = { backend },
        recoverOrphanedGuard = { backend.events += "recover" },
        acquireEgressGuard = {
            backend.events += "protect"
            AutoCloseable { backend.events += "release" }
        },
    )

    @Test
    fun `DNS rollback failure retains the guard until an exact restore succeeds`() {
        val guarded = plan.copy(
            bypassLan = true,
            tunnelRoutes = DesktopLanRoutePolicy.tunnelRoutes(false),
            dnsServers = listOf("192.0.2.1"),
        )
        val write = IOException("route")
        val restore = IOException("DNS")
        backend.writeFailure = write
        backend.restoreFailure = restore
        val error = assertThrows(RouteConfigurationException::class.java) { configurator.activate(guarded) }
        assertSame(write, error.cause)
        assertSame(restore, write.suppressed.single())
        assertEquals(listOf("protect", "dns", "add $endpoint", "remove $endpoint", "dns"), backend.events)
        assertEquals(guarded.dnsServers, backend.dns.ipv4)
        backend.restoreFailure = null
        val pending = requireNotNull(error.pendingCleanup)
        pending.close()
        pending.close()
        assertTrue(backend.dns.ipv4.isEmpty())
        assertEquals(listOf("dns", "release"), backend.events.takeLast(2))
        assertEquals(1, backend.events.count { it == "release" })
    }

    @Test
    fun `egress validation requires a distinct hardware peer and a live tunnel`() {
        val candidate = plan.copy(tunnelRoutes = emptyList(), egressOnly = true)
        val valid = backend.upstream
        configurator.verifyEgressTarget(candidate)
        for (invalid in listOf(
            valid.copy(tunnelIfIndex = 0),
            valid.copy(interfaceIndex = valid.tunnelIfIndex),
            valid.copy(hardwareInterface = false),
        )) {
            backend.upstream = invalid
            assertThrows(IllegalArgumentException::class.java) { configurator.verifyEgressTarget(candidate) }
        }
    }

    @Test
    fun `Telegram verification checks the selected host prefix and tunnel after lookup`() {
        val address = "149.154.175.50"
        val valid = backend.upstream.copy(interfaceIndex = 7, selectedPrefix = "$address/32")
        backend.upstream = valid
        assertSame(valid, configurator.verifyWarpTelegramRoute("ozero", address))
        for (invalid in listOf(valid.copy(interfaceIndex = 3), valid.copy(selectedPrefix = "0.0.0.0/0"))) {
            backend.upstream = invalid
            assertThrows(IllegalArgumentException::class.java) {
                configurator.verifyWarpTelegramRoute("ozero", address)
            }
        }
    }

    @Test
    fun `invalid WARP targets fail before any adapter lookup`() {
        for (address in listOf("2001:db8::1", "198.51.100.8")) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                configurator.verifyWarpTelegramRoute("ozero", address)
            }
            assertEquals("WARP Telegram route verification requires an allowlisted IPv4 endpoint", failure.message)
        }
        assertThrows(IllegalArgumentException::class.java) { configurator.verifyEgressTarget(plan) }
        assertTrue(backend.events.isEmpty())
    }

    @Test
    fun `a widened mutable bypass list cannot evade host prefix validation`() {
        val bypasses = mutableListOf(endpoint)
        val candidate = plan.copy(bypassRoutes = bypasses)
        bypasses += "198.51.100.0/24"
        val failure = assertThrows(IllegalArgumentException::class.java) { configurator.activate(candidate) }
        assertTrue(failure.message.orEmpty().contains("host routes"))
        assertTrue(backend.events.isEmpty())
    }

    @Test
    fun `a cleared bypass list fails before opening the backend`() {
        val bypasses = mutableListOf(endpoint)
        val candidate = plan.copy(bypassRoutes = bypasses)
        bypasses.clear()
        val failure = assertThrows(IllegalArgumentException::class.java) { configurator.activate(candidate) }
        assertEquals("Windows routes require an upstream endpoint", failure.message)
        assertTrue(backend.events.isEmpty())
    }

    @Test
    fun `changed upstream after installation rolls back and retains failed cleanup under the guard`() {
        val guarded = plan.copy(bypassLan = true, tunnelRoutes = DesktopLanRoutePolicy.tunnelRoutes(false))
        val valid = backend.upstream
        for (changed in listOf(
            valid.copy(interfaceIndex = valid.tunnelIfIndex),
            valid.copy(interfaceIndex = 4),
            valid.copy(nextHop = "192.0.2.2"),
            valid.copy(hardwareInterface = false),
        )) {
            backend.lookups = 0
            backend.afterUpstream = changed
            backend.removeFailurePrefix = endpoint
            val failure = assertThrows(RouteConfigurationException::class.java) { configurator.activate(guarded) }
            assertTrue(failure.cause is RouteConfigurationException)
            assertEquals(1, failure.cause!!.suppressed.size)
            assertTrue("protect" in backend.events)
            assertTrue("release" !in backend.events)
            val pending = requireNotNull(failure.pendingCleanup)
            backend.events.clear()
            backend.removeFailurePrefix = null
            pending.close()
            pending.close()
            assertEquals(listOf("remove $endpoint", "release"), backend.events)
            backend.events.clear()
        }
    }

    @Test
    fun `DNS requires guarded routes and LAN bypass restores DNS before guard release`() {
        val dnsPlan = plan.copy(dnsServers = listOf("192.0.2.1"))
        assertThrows(IllegalArgumentException::class.java) { configurator.activate(dnsPlan) }
        assertTrue(backend.events.isEmpty())

        val lan = dnsPlan.copy(bypassLan = true, tunnelRoutes = DesktopLanRoutePolicy.tunnelRoutes(false))
        configurator.activate(lan).use {
            assertEquals(WindowsDnsSnapshot(dnsPlan.dnsServers, emptyList()), backend.dns)
            assertEquals(listOf("protect", "dns"), backend.events.take(2))
        }
        assertEquals(WindowsDnsSnapshot(emptyList(), emptyList()), backend.dns)
        assertEquals(listOf("dns", "release"), backend.events.takeLast(2))
    }

    @Test
    fun `recovery without a DNS journal still removes orphaned guards`() {
        configurator.recoverServiceNetworkState()
        assertEquals(listOf("recover"), backend.events)
    }

    @Test
    fun `a single conflicting route aborts activation even after an exact match`() {
        val upstream = RouteEntry(endpoint, 3, "192.0.2.1", 10)
        val onLink = RouteEntry(tunnel, 7, "0.0.0.0", 10)
        for (conflict in listOf(
            upstream.copy(nextHop = "192.0.2.2"),
            upstream.copy(interfaceIndex = 8),
            onLink.copy(nextHop = "192.0.2.1"),
            onLink.copy(interfaceIndex = 8),
        )) {
            backend.existing = listOf(upstream, onLink, conflict)
            val failure = assertThrows(RouteConfigurationException::class.java) { configurator.activate(plan) }
            assertTrue(failure.message.orEmpty().contains(conflict.destinationPrefix))
            assertEquals(listOf("recover"), backend.events)
            backend.events.clear()
        }
        backend.existing = listOf(upstream, onLink)
        configurator.activate(plan).close()
        assertEquals(listOf("recover"), backend.events)
    }

    @Test
    fun `adapter collisions nonphysical peers and overlapping tunnel targets abort before adding routes`() {
        val valid = backend.upstream
        for (invalid in listOf(
            valid.copy(tunnelIfIndex = 0),
            valid.copy(interfaceIndex = valid.tunnelIfIndex),
            valid.copy(hardwareInterface = false),
        )) {
            backend.upstream = invalid
            assertThrows(RouteConfigurationException::class.java) { configurator.activate(plan) }
        }
        backend.upstream = valid
        val conflict = plan.copy(tunnelRoutes = listOf(endpoint))
        val failure = assertThrows(RouteConfigurationException::class.java) { configurator.activate(conflict) }
        assertTrue(failure.message.orEmpty().contains("exactly matches"))
        assertEquals(List(4) { "recover" }, backend.events)
    }

    @Test
    fun `failed writes roll back the attempted route and preserve the original failure`() {
        val invalid = IllegalArgumentException("invalid tuple")
        val io = IOException("route write failed")
        for (cause in listOf(invalid, io)) {
            backend.writeFailure = cause
            val failure = assertThrows(Exception::class.java) { configurator.activate(plan) }
            if (cause === invalid) {
                assertSame(invalid, failure)
            } else {
                assertTrue(failure is RouteConfigurationException)
                assertSame(io, failure.cause)
            }
            assertEquals(listOf("recover", "add $endpoint", "remove $endpoint"), backend.events)
            backend.events.clear()
        }
    }

    private class SnapshotBackend : WindowsRouteBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        val events = mutableListOf<String>()
        var upstream = UpstreamRoute(7, 3, "192.0.2.1", "0.0.0.0/0", true)
        var afterUpstream: UpstreamRoute? = null
        var lookups = 0
        var removeFailurePrefix: String? = null
        var existing = emptyList<RouteEntry>()
        var writeFailure: Exception? = null
        var restoreFailure: IOException? = null
        var dns = WindowsDnsSnapshot(emptyList(), emptyList())

        override fun findRoute(interfaceName: String, address: String): UpstreamRoute {
            lookups++
            return if (lookups > 1) afterUpstream ?: upstream else upstream
        }
        override fun existingRoutes(prefix: String) = existing.filter { it.destinationPrefix == prefix }
        override fun findBridgeAdapter(interfaceName: String): String = error("Unexpected bridge lookup")
        override fun addRoute(entry: RouteEntry) {
            events += "add ${entry.destinationPrefix}"
            writeFailure?.let { throw it }
        }
        override fun removeRoute(entry: RouteEntry) {
            events += "remove ${entry.destinationPrefix}"
            if (entry.destinationPrefix == removeFailurePrefix) throw IOException("route removal failed")
        }
        override fun snapshot(interfaceIndex: Int) = dns
        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
            events += "dns"
            if (ipv4.isEmpty() && ipv6.isEmpty()) restoreFailure?.let { throw it }
            dns = WindowsDnsSnapshot(ipv4, ipv6)
        }
    }
}
