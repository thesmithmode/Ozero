package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.UUID

class WindowsNetworkLeaseServiceTest {
    private val caller = WindowsPipeCaller("S-1-5-21-100-200-300-1001", sessionId = 1, processId = 44, local = true)
    private val plan = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    @Test
    fun `service journals before network changes and retains lease until cleanup`() {
        val events = mutableListOf<String>()
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                events += "activate"
                return AutoCloseable { events += "cleanup" }
            }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist"
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }
            override fun clear(leaseId: UUID) {
                events += "clear"
            }
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val id = UUID.randomUUID()

        service.start(caller, id, plan)
        service.stop(caller, id)

        assertEquals(listOf("persist", "activate", "active", "cleanup", "clear"), events)
    }

    @Test
    fun `failed network cleanup keeps service lease and recovery record`() {
        val events = mutableListOf<String>()
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable =
                AutoCloseable {
                    events += "cleanup"
                    error("WFP rollback failed")
                }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist"
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }
            override fun clear(leaseId: UUID) {
                events += "clear"
            }
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val id = UUID.randomUUID()
        service.start(caller, id, plan)

        assertThrows(IllegalStateException::class.java) { service.stop(caller, id) }
        assertThrows(IllegalStateException::class.java) { service.start(caller, UUID.randomUUID(), plan) }
        assertEquals(listOf("persist", "active", "cleanup"), events)
    }

    @Test
    fun `lease cannot be stopped by another caller or noninteractive session`() {
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable { }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val id = UUID.randomUUID()
        service.start(caller, id, plan)

        assertThrows(IllegalArgumentException::class.java) {
            service.stop(caller.copy(sessionId = 0), id)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.stop(caller.copy(processId = 0), id)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.stop(caller.copy(userSid = "S-1-5-18"), id)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.stop(caller.copy(processId = 45), id)
        }
        service.stop(caller, id)
    }

    @Test
    fun `pipe disconnect releases only its own active network lease`() {
        var cleanupCount = 0
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable { cleanupCount++ }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val id = UUID.randomUUID()
        service.start(caller, id, plan)
        service.releaseAfterPipeDisconnect(caller.copy(processId = caller.processId + 1))
        assertEquals(0, cleanupCount)
        service.releaseAfterPipeDisconnect(caller)
        assertEquals(1, cleanupCount)
    }

    @Test
    fun `failed disconnect cleanup blocks new owners until service retry succeeds`() {
        var cleanupAttempts = 0
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable {
                cleanupAttempts++
                if (cleanupAttempts == 1) error("transient route cleanup failure")
            }
        }
        var journalClears = 0
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) {
                journalClears++
            }
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val originalId = UUID.randomUUID()
        val nextOwner = caller.copy(processId = caller.processId + 1)
        service.start(caller, originalId, plan)

        assertThrows(IllegalStateException::class.java) { service.releaseAfterPipeDisconnect(caller) }
        assertThrows(IllegalStateException::class.java) { service.start(nextOwner, UUID.randomUUID(), plan) }
        assertEquals(0, journalClears)

        service.retryDisconnectedOwnerCleanup()

        assertEquals(2, cleanupAttempts)
        assertEquals(1, journalClears)
        service.start(nextOwner, UUID.randomUUID(), plan)
    }

    @Test
    fun `WARP flow permits are service owned and removed before route guard`() {
        val events = mutableListOf<String>()
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
            warpTelegramRoutes = listOf(
                ru.ozero.desktop.vpn.routing.WarpTelegramRoute("ozero-warp", "149.154.175.50/32"),
            ),
        )
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable { events += "route-close" }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        }
        val backend = WindowsWarpFlowLeaseBackend { flow ->
            assertEquals("149.154.175.50", flow.remoteAddress)
            assertEquals(443, flow.remotePort)
            events += "permit"
            AutoCloseable { events += "flow-close" }
        }
        val service = WindowsNetworkLeaseService(
            configurator,
            journal,
            backend,
        )
        val leaseId = UUID.randomUUID()
        val flowId = UUID.randomUUID()
        service.start(caller, leaseId, plan)
        service.permitWarpFlow(
            caller,
            leaseId,
            flowId,
            "ozero-warp",
            12,
            "10.20.30.40",
            50_123,
            "149.154.175.50",
        )
        assertThrows(IllegalArgumentException::class.java) {
            service.permitWarpFlow(
                caller,
                leaseId,
                UUID.randomUUID(),
                "other",
                12,
                "10.20.30.40",
                50_124,
                "149.154.175.50",
            )
        }
        service.stop(caller, leaseId)

        assertEquals(listOf("permit", "flow-close", "route-close"), events)
    }

    @Test
    fun `Windows IPv4-only WARP plan permits only an allowlisted SOCKS flow through the service`() {
        val config = when (
            val parsed = DesktopWarpProfile.parse(
                """
                [Interface]
                PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                Address = 10.64.0.2/32
                DNS = 1.1.1.1

                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                AllowedIPs = 0.0.0.0/0
                Endpoint = 198.51.100.1:2408
                """.trimIndent(),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile.config
            else -> error("Test WARP profile must parse")
        }
        val plan = DesktopWarpRoutePlanFactory.create(config, linux = false).routePlan
        val events = mutableListOf<String>()
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable { events += "route-close" }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        }
        val service = WindowsNetworkLeaseService(
            configurator,
            journal,
            WindowsWarpFlowLeaseBackend { flow ->
                events += "permit:${flow.remoteAddress}"
                AutoCloseable { events += "flow-close" }
            },
        )
        val leaseId = UUID.randomUUID()

        service.start(caller, leaseId, plan)
        service.permitWarpFlow(
            caller,
            leaseId,
            UUID.randomUUID(),
            plan.interfaceName,
            12,
            "10.64.0.2",
            50_123,
            "149.154.175.50",
        )
        assertThrows(IllegalArgumentException::class.java) {
            service.permitWarpFlow(
                caller,
                leaseId,
                UUID.randomUUID(),
                plan.interfaceName,
                12,
                "10.64.0.2",
                50_124,
                "198.51.100.2",
            )
        }
        service.stop(caller, leaseId)

        assertEquals(listOf("permit:149.154.175.50", "flow-close", "route-close"), events)
    }

    @Test
    fun `failed activation leaves pending journal when cleanup is unconfirmed`() {
        val events = mutableListOf<String>()
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                throw IllegalStateException("activation failed")
            }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist"
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }
            override fun clear(leaseId: UUID) {
                events += "clear"
            }
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        assertThrows(IllegalStateException::class.java) { service.start(caller, UUID.randomUUID(), plan) }
        assertEquals(listOf("persist"), events)
    }
}
