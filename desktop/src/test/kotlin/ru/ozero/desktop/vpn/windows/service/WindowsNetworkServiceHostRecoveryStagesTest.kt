package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WindowsDnsBackend
import ru.ozero.desktop.vpn.routing.WindowsDnsSnapshot

class WindowsNetworkServiceHostRecoveryStagesTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `exhausted startup recovery propagates the final failure without another delay`() {
        val events = mutableListOf<String>()
        val failures = listOf(IOException("first"), IOException("last"))
        var attempt = 0
        val recovery = WindowsNetworkServiceStartupRecovery(maxAttempts = 2, retryDelay = { events += "delay" })

        val failure = assertThrows(IOException::class.java) {
            recovery.recover(
                recover = { throw failures[attempt++] },
                onFailure = { events += it.message.orEmpty() },
            )
        }

        assertSame(failures.last(), failure)
        assertEquals(listOf("first", "delay", "last"), events)
        assertEquals(2, attempt)
    }

    @Test
    fun `interrupted recovery exits without reporting or retrying`() {
        val interrupted = InterruptedException("cancelled")
        val recovery = WindowsNetworkServiceStartupRecovery(retryDelay = { error("unexpected delay") })
        val failure = assertThrows(InterruptedException::class.java) {
            recovery.recover(
                recover = { throw interrupted },
                onFailure = { error("unexpected failure report") },
            )
        }
        assertSame(interrupted, failure)
    }

    @Test
    fun `host retries later recovery stages without opening clients or clearing earlier journals`() {
        val journal = WindowsNetworkServiceJournal(temp)
        prepareRecoveryJournals(journal)
        val events = mutableListOf<String>()
        var networkRecoveryAttempts = 0
        var clientsAccepted = false
        var currentDns = WindowsDnsSnapshot(emptyList(), emptyList())
        val dnsBackend = object : WindowsDnsBackend {
            override fun owner(interfaceIndex: Int, expectedName: String) =
                ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                    interfaceIndex,
                    "00000000-0000-0000-0000-000000000001",
                    expectedName,
                )

            override fun snapshot(interfaceIndex: Int): WindowsDnsSnapshot = currentDns
            override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) {
                events += "dns-restored"
                currentDns = WindowsDnsSnapshot(ipv4, ipv6)
            }
        }
        val warpBackend = retryingWarpBackend(events)
        val leases = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("not used")
            },
            journal = journal,
            warpJournal = journal,
            warpBackend = warpBackend,
        )
        var failureCount = 0
        val startupRecovery = WindowsNetworkServiceStartupRecovery(retryDelay = {})

        startupRecovery.recover(
            recover = {
                leases.recoverBeforeAcceptingClients(
                    recoverHevProcesses = { events += "hev-recovery" },
                    recoverWarpTunnel = { journal.recoverWarpTunnel(warpBackend) },
                    recoverNetworkState = {
                        networkRecoveryAttempts++
                        events += "network-recovery-$networkRecoveryAttempts"
                        if (networkRecoveryAttempts == 1) error("network recovery is temporarily unavailable")
                        journal.recover(dnsBackend)
                    },
                )
            },
            onFailure = {
                failureCount++
                events += "recovery-failed-$failureCount"
                assertFalse(clientsAccepted)
                assertTrue(Files.exists(temp.resolve("network-lease.bin")))
                assertTrue(Files.exists(temp.resolve("dns-recovery.bin")))
                assertEquals(failureCount == 1, Files.exists(temp.resolve("warp-lease.bin")))
            },
        )
        clientsAccepted = true

        assertRecoveryEvents(events)
        assertTrue(clientsAccepted)
        assertFalse(Files.exists(temp.resolve("warp-lease.bin")))
        assertFalse(Files.exists(temp.resolve("network-lease.bin")))
        assertFalse(Files.exists(temp.resolve("dns-recovery.bin")))
        assertEquals(previousDns(), currentDns)
    }

    private fun prepareRecoveryJournals(journal: WindowsNetworkServiceJournal) {
        val ownerSid = "S-1-5-21-1-2-3-1001"
        val warpLeaseId = UUID.randomUUID()
        val routeLeaseId = UUID.randomUUID()
        val routePlan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
        )
        val previousDns = previousDns()
        journal.persistWarpPending(warpLeaseId, ownerSid, "ozero123456789")
        journal.persistPending(routeLeaseId, ownerSid, routePlan)
        journal.recordTestDns(17, previousDns)
    }

    private fun previousDns() = WindowsDnsSnapshot(listOf("9.9.9.9"), listOf("2001:4860:4860::8888"))

    private fun assertRecoveryEvents(events: List<String>) {
        assertEquals(
            listOf(
                "hev-recovery",
                "warp-recovery-1",
                "recovery-failed-1",
                "hev-recovery",
                "warp-recovery-2",
                "network-recovery-1",
                "recovery-failed-2",
                "hev-recovery",
                "network-recovery-2",
                "dns-restored",
            ),
            events,
        )
    }

    private fun retryingWarpBackend(events: MutableList<String>): WindowsWarpTunnelBackend {
        var tunnelRecoveryAttempts = 0
        return object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan = error("not used")

            override fun install(configIni: String, tunnelName: String): AutoCloseable = error("not used")

            override fun recover(tunnelName: String) {
                tunnelRecoveryAttempts++
                events += "warp-recovery-$tunnelRecoveryAttempts"
                if (tunnelRecoveryAttempts == 1) error("tunnel cleanup is still pending")
            }
        }
    }
}
