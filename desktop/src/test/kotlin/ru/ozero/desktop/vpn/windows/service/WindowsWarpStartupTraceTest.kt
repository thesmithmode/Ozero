package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.UUID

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
