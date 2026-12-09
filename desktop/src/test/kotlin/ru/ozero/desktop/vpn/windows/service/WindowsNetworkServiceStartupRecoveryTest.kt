package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class WindowsNetworkServiceStartupRecoveryTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `startup recovery retries journaled cleanup and opens clients only after recovery succeeds`() {
        val journal = WindowsNetworkServiceJournal(temp)
        journal.persistWarpPending(UUID.randomUUID(), "S-1-5-21-1-2-3-1001", "ozero123456789")
        var tunnelRecoveryAttempts = 0
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan = error("not used")

            override fun install(configIni: String, tunnelName: String): AutoCloseable = error("not used")

            override fun recover(tunnelName: String) {
                tunnelRecoveryAttempts++
                if (tunnelRecoveryAttempts == 1) error("cleanup incomplete")
            }
        }
        val leases = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable { }
            },
            journal = journal,
            warpJournal = journal,
            warpBackend = backend,
        )
        val failures = mutableListOf<Throwable>()
        var acceptedClients = false
        val recovery = WindowsNetworkServiceStartupRecovery(retryDelay = {})

        recovery.recover(
            recover = {
                leases.recoverBeforeAcceptingClients(
                    recoverHevProcesses = {},
                    recoverWarpTunnel = { journal.recoverWarpTunnel(backend) },
                    recoverNetworkState = {},
                )
            },
            onFailure = { failure ->
                failures += failure
                journal.recordFailure("RECOVERY", failure)
                assertFalse(acceptedClients)
                assertTrue(Files.exists(temp.resolve("warp-lease.bin")))
            },
        )
        acceptedClients = true

        assertEquals(2, tunnelRecoveryAttempts)
        assertEquals(1, failures.size)
        assertTrue(acceptedClients)
        assertFalse(Files.exists(temp.resolve("warp-lease.bin")))
    }
}
