package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.UUID
import java.util.concurrent.CancellationException

class WindowsWarpStartupTraceTest {
    private val caller = WindowsPipeCaller("S-1-5-21-100-200-300-1001", sessionId = 1, processId = 44, local = true)
    private val basePlan = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = emptyList(),
        bypassRoutes = listOf("198.51.100.8/32"),
        egressOnly = true,
    )

    @Test
    fun `handshake verdict records only fixed code and preserves unverified egress lease`() {
        for (confirmed in listOf(true, false)) {
            val stages = mutableListOf<WindowsWarpStartupStage>()
            val lease = UUID.randomUUID()
            var closed = 0
            val backend = object : WindowsWarpTunnelBackend by failingInstallBackend() {
                override fun install(configIni: String, tunnelName: String) = AutoCloseable { closed++ }
                override fun awaitHandshake(tunnelName: String, installedAt: Long) = confirmed
            }
            val service = createService(recordingWarpJournal(stages), backend)

            service.startWarp(caller, lease, "sensitive profile", bypassLan = false, egressOnly = true)

            val verdict = if (confirmed) {
                WindowsWarpStartupStage.HANDSHAKE_CONFIRMED
            } else {
                WindowsWarpStartupStage.HANDSHAKE_UNVERIFIED
            }
            assertEquals(verdict, stages[stages.indexOf(WindowsWarpStartupStage.TUNNEL_INSTALLED) + 1])
            assertEquals(WindowsWarpStartupStage.LEASE_PUBLISHED, stages.last())
            assertEquals(0, closed)
            service.stop(caller, lease)
            assertEquals(1, closed)
        }
    }

    @Test
    fun `cancelling handshake closes installed tunnel before any lease is published`() {
        val stages = mutableListOf<WindowsWarpStartupStage>()
        var closed = 0
        val backend = object : WindowsWarpTunnelBackend by failingInstallBackend() {
            override fun install(configIni: String, tunnelName: String) = AutoCloseable { closed++ }
            override fun awaitHandshake(tunnelName: String, installedAt: Long): Boolean =
                throw CancellationException()
        }
        val service = createService(recordingWarpJournal(stages), backend)

        assertThrows(CancellationException::class.java) {
            service.startWarp(caller, UUID.randomUUID(), "sensitive profile", bypassLan = false, egressOnly = true)
        }

        assertEquals(1, closed)
        assertFalse(WindowsWarpStartupStage.LEASE_PUBLISHED in stages)
        assertEquals(WindowsWarpStartupStage.FAILURE_CLEANUP_COMPLETE, stages.last())
    }

    @Test
    fun `WARP install failure records only fixed phase codes and cleanup result`() {
        val stages = mutableListOf<WindowsWarpStartupStage>()
        val warpJournal = recordingWarpJournal(stages)
        val backend = failingInstallBackend()
        val service = createService(warpJournal, backend)

        assertThrows(IllegalArgumentException::class.java) {
            service.startWarp(caller, UUID.randomUUID(), "sensitive profile", bypassLan = false, egressOnly = true)
        }

        assertEquals(
            listOf(
                WindowsWarpStartupStage.PLAN_VALIDATION_STARTED,
                WindowsWarpStartupStage.PLAN_VALIDATED,
                WindowsWarpStartupStage.PENDING_JOURNAL_STARTED,
                WindowsWarpStartupStage.PENDING_JOURNALED,
                WindowsWarpStartupStage.TUNNEL_INSTALL_STARTED,
                WindowsWarpStartupStage.FAILED_TUNNEL_INSTALL,
                WindowsWarpStartupStage.FAILURE_CLEANUP_STARTED,
                WindowsWarpStartupStage.FAILURE_CLEANUP_COMPLETE,
            ),
            stages,
        )
        assertFalse(stages.joinToString { it.code }.contains("sensitive"))
    }

    private fun recordingWarpJournal(stages: MutableList<WindowsWarpStartupStage>) =
        object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = Unit
            override fun markWarpActive(leaseId: UUID) = Unit
            override fun clearWarp(leaseId: UUID) = Unit
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
            override fun recordWarpStartupStage(stage: WindowsWarpStartupStage) {
                stages += stage
            }
        }

    private fun failingInstallBackend() = object : WindowsWarpTunnelBackend {
        override fun validateAndBuildPlan(
            configIni: String,
            tunnelName: String,
            bypassLan: Boolean,
            egressOnly: Boolean,
        ): RoutePlan = basePlan.copy(interfaceName = tunnelName)

        override fun install(configIni: String, tunnelName: String): AutoCloseable =
            throw IllegalArgumentException("sensitive runtime detail")

        override fun recover(tunnelName: String) = Unit
    }

    private fun createService(
        warpJournal: WindowsWarpTunnelJournal,
        backend: WindowsWarpTunnelBackend,
    ) = WindowsNetworkLeaseService(
        configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = error("egress startup has no route lease")
        },
        journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        },
        warpJournal = warpJournal,
        warpBackend = backend,
    )
}
