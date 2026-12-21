package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsRouteConfiguratorRecoveryTest {
    @Test
    fun `route rollback keeps DNS and egress guard until the failed owned route is removed`() {
        val events = mutableListOf<String>()
        val backend = RecoveryBackend(events)
        val journal = object : WindowsDnsRecoveryJournal {
            override fun recordBeforeMutation(interfaceIndex: Int, snapshot: WindowsDnsSnapshot) {
                events += "dns-journal-record"
            }
            override fun clearAfterRestore(interfaceIndex: Int) {
                events += "dns-journal-clear"
            }
            override fun recover(backend: WindowsDnsBackend) = Unit
        }
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { backend },
            recoverOrphanedGuard = {},
            dnsRecoveryJournal = journal,
            acquireEgressGuard = {
                events += "guard-acquire"
                AutoCloseable { events += "guard-close" }
            },
        )
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("203.0.113.8/32"),
            dnsServers = listOf("1.1.1.1"),
        )

        val failure = org.junit.jupiter.api.Assertions.assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(plan)
        }
        val cleanup = checkNotNull(failure.pendingCleanup)

        assertEquals(
            listOf(
                "guard-acquire",
                "dns-journal-record",
                "dns-set-desired",
                "route-add:203.0.113.8/32",
                "route-add:0.0.0.0/0",
                "route-remove:0.0.0.0/0",
                "route-remove:203.0.113.8/32",
            ),
            events,
        )
        assertFalse("dns-set-restore" in events)
        assertFalse("guard-close" in events)

        cleanup.close()
        cleanup.close()

        assertEquals(
            listOf(
                "guard-acquire",
                "dns-journal-record",
                "dns-set-desired",
                "route-add:203.0.113.8/32",
                "route-add:0.0.0.0/0",
                "route-remove:0.0.0.0/0",
                "route-remove:203.0.113.8/32",
                "route-remove:0.0.0.0/0",
                "dns-set-restore",
                "dns-journal-clear",
                "guard-close",
            ),
            events,
        )
        assertTrue(backend.added.isEmpty())
    }

    private class RecoveryBackend(private val events: MutableList<String>) : WindowsRouteBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        private val previousDns = WindowsDnsSnapshot(listOf("8.8.8.8"), emptyList())
        private var currentDns = previousDns
        private var failFirstRemoval = true
        val added = mutableListOf<RouteEntry>()

        override fun findRoute(interfaceName: String, address: String) = if (added.isEmpty()) {
            UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true)
        } else {
            UpstreamRoute(7, 2, "192.0.2.254", "0.0.0.0/0", true)
        }

        override fun findBridgeAdapter(interfaceName: String): String = error("not used")

        override fun existingRoutes(prefix: String): List<RouteEntry> = emptyList()

        override fun addRoute(entry: RouteEntry) {
            events += "route-add:${entry.destinationPrefix}"
            added += entry
        }

        override fun removeRoute(entry: RouteEntry) {
            events += "route-remove:${entry.destinationPrefix}"
            if (failFirstRemoval) {
                failFirstRemoval = false
                error("simulated transient route removal failure")
            }
            added.remove(entry)
        }

        override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = currentDns

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
            currentDns = WindowsDnsSnapshot(ipv4, ipv6)
            events += if (currentDns == previousDns) "dns-set-restore" else "dns-set-desired"
        }
    }
}
