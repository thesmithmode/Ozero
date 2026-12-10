package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.UUID

class WindowsNetworkLeaseServiceWarpPlanBoundaryTest {
    private val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)

    @Test
    fun `WARP backend plan identity mismatch fails before journaling or installing`() {
        val events = mutableListOf<String>()
        val journal = warpJournal(events)
        val backend = backend(
            onValidate = { tunnelName, _, _ -> plan(tunnelName).copy(interfaceName = "foreign-tunnel") },
            onInstall = { _, _ -> error("invalid backend plan must not install a tunnel") },
        )
        val service = createService(journal, backend)
        val stages = mutableListOf<WindowsWarpStartupStage>()

        assertThrows(IllegalArgumentException::class.java) {
            service.startWarp(caller, UUID.randomUUID(), "profile", false, true, stages::add)
        }

        assertEquals(
            listOf(WindowsWarpStartupStage.PLAN_VALIDATION_STARTED, WindowsWarpStartupStage.FAILED_PLAN_VALIDATION),
            stages,
        )
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `WARP rejects egress policy combined with LAN bypass before backend work`() {
        val events = mutableListOf<String>()
        val service = createService(
            warpJournal(events),
            backend(
                onValidate = { _, _, _ -> error("invalid policy must fail before backend validation") },
                onInstall = { _, _ -> error("invalid policy must fail before tunnel install") },
            ),
        )

        val failure = assertThrows(IllegalArgumentException::class.java) {
            service.startWarp(caller, UUID.randomUUID(), "profile", bypassLan = true, egressOnly = true)
        }

        assertEquals("WARP egress mode cannot bypass LAN", failure.message)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `WARP startup stage callback failures do not interrupt successful lifecycle`() {
        val events = mutableListOf<String>()
        val stages = mutableListOf<WindowsWarpStartupStage>()
        val leaseId = UUID.randomUUID()
        val service = createService(
            warpJournal(events),
            backend(
                onValidate = { tunnelName, bypassLan, egressOnly -> plan(tunnelName, bypassLan, egressOnly) },
                onInstall = { _, _ ->
                    events += "tunnel-install"
                    AutoCloseable { events += "tunnel-close" }
                },
            ),
        )
        val name = service.startWarp(
            caller = caller,
            leaseId = leaseId,
            configIni = "profile",
            bypassLan = false,
            egressOnly = true,
            onStartupStage = { stage ->
                stages += stage
                error("telemetry callback failed")
            },
        )

        service.stop(caller, leaseId)
        assertTrue(name.matches(Regex("ozero[A-Za-z0-9]{9}")))
        assertEquals(listOf("warp-pending", "tunnel-install", "warp-active", "tunnel-close", "warp-clear"), events)
        assertEquals(WindowsWarpStartupStage.LEASE_PUBLISHED, stages.last())
    }

    private fun createService(
        warpJournal: WindowsWarpTunnelJournal,
        backend: WindowsWarpTunnelBackend,
    ) = WindowsNetworkLeaseService(
        configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = error("egress-only WARP does not install routes")
        },
        journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = error("no route journal")
            override fun markActive(leaseId: UUID) = error("no route journal")
            override fun clear(leaseId: UUID) = error("no route journal")
        },
        warpJournal = warpJournal,
        warpBackend = backend,
    )

    private fun warpJournal(events: MutableList<String>) = object : WindowsWarpTunnelJournal {
        override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) {
            events += "warp-pending"
        }
        override fun markWarpActive(leaseId: UUID) {
            events += "warp-active"
        }
        override fun clearWarp(leaseId: UUID) {
            events += "warp-clear"
        }
        override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
    }

    private fun backend(
        onValidate: (String, Boolean, Boolean) -> RoutePlan,
        onInstall: (String, String) -> AutoCloseable,
    ) = object : WindowsWarpTunnelBackend {
        override fun validateAndBuildPlan(
            configIni: String,
            tunnelName: String,
            bypassLan: Boolean,
            egressOnly: Boolean,
        ) = onValidate(tunnelName, bypassLan, egressOnly)
        override fun install(configIni: String, tunnelName: String) = onInstall(configIni, tunnelName)
        override fun recover(tunnelName: String) = Unit
    }

    private fun plan(tunnelName: String, bypassLan: Boolean = false, egressOnly: Boolean = true) = RoutePlan(
        interfaceName = tunnelName,
        fwmark = null,
        tunnelRoutes = emptyList(),
        bypassRoutes = listOf("198.51.100.8/32"),
        bypassLan = bypassLan,
        egressOnly = egressOnly,
    )
}
