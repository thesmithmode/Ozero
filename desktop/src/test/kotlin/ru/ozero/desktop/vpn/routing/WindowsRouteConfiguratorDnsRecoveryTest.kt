package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsRouteConfiguratorDnsRecoveryTest {
    @Test
    fun `failed DNS apply retains recovery journal and egress guard until DNS restore succeeds`() {
        val events = mutableListOf<String>()
        val backend = DnsRecoveryBackend(events)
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
                "dns-restore-failed",
                "dns-restore-failed",
            ),
            events,
        )
        assertEquals(WindowsDnsSnapshot(listOf("1.1.1.1"), emptyList()), backend.currentDns)

        backend.failedRestoresRemaining = 0
        cleanup.close()

        assertEquals(
            listOf(
                "guard-acquire",
                "dns-journal-record",
                "dns-set-desired",
                "dns-restore-failed",
                "dns-restore-failed",
                "dns-set-restore",
                "dns-journal-clear",
                "guard-close",
            ),
            events,
        )
        assertEquals(backend.initialDns, backend.currentDns)
        assertTrue(backend.addedRoutes.isEmpty())
    }

    private class DnsRecoveryBackend(private val events: MutableList<String>) : WindowsRouteBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        val initialDns = WindowsDnsSnapshot(listOf("8.8.8.8"), emptyList())
        var currentDns = initialDns
        var failedRestoresRemaining = 2
        private var desiredApplyPending = true
        val addedRoutes = mutableListOf<RouteEntry>()

        override fun findRoute(interfaceName: String, address: String) =
            UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true)

        override fun findBridgeAdapter(interfaceName: String): String = error("not used")

        override fun existingRoutes(prefix: String): List<RouteEntry> = emptyList()

        override fun addRoute(entry: RouteEntry) {
            events += "route-add:${entry.destinationPrefix}"
            addedRoutes += entry
        }

        override fun removeRoute(entry: RouteEntry) {
            events += "route-remove:${entry.destinationPrefix}"
            addedRoutes.remove(entry)
        }

        override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = currentDns

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
            val requested = WindowsDnsSnapshot(ipv4, ipv6)
            if (requested == initialDns && failedRestoresRemaining > 0) {
                failedRestoresRemaining--
                events += "dns-restore-failed"
                error("simulated DNS restore failure")
            }
            currentDns = requested
            if (requested == initialDns) {
                events += "dns-set-restore"
            } else {
                events += "dns-set-desired"
                if (desiredApplyPending) {
                    desiredApplyPending = false
                    error("simulated partial DNS apply")
                }
            }
        }
    }
}
