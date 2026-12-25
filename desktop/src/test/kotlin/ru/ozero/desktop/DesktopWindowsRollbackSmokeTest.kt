package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupOutcome
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.windows.service.WindowsWarpTunnelServiceBackend
import ru.ozero.enginewarp.WarpConfParser
import ru.ozero.enginewarp.WarpIniBuilder
import ru.ozero.desktop.vpn.routing.DesktopLanRoutePolicy
import ru.ozero.desktop.vpn.routing.RoutePlan

class DesktopWindowsRollbackSmokeTest {
    private class Probe {
        val stages = mutableListOf<String>()
        var queries = 0
        var starts = 0
        var closes = 0
        var failFirstClose = false
        var tunnel: String? = "ozero123456789"
        var initial = emptyList<String>()
        var active = listOf("192.0.2.77/32|ozero")
        var restored = emptyList<String>()
        var servicePresent = true
        var serviceLeaked = false
        var startupFailure = false

        fun run() = DesktopWindowsPackageSmoke.verifyInstalledWarpFailureRollback(
            reportStage = { stages += it },
            snapshot = { prefixes ->
                assertTrue(prefixes.containsAll(listOf("192.0.2.77/32", "198.51.100.1/32")))
                when (++queries) {
                    1 -> initial
                    2 -> active
                    3 -> restored
                    else -> error("unexpected snapshot")
                }
            },
            serviceExists = { name ->
                assertEquals(tunnel, name)
                if (closes == 0) servicePresent else serviceLeaked
            },
            startup = { _, bypassLan ->
                assertTrue(!bypassLan)
                starts++
                if (startupFailure) {
                    StartupOutcome.Failed(IllegalStateException("broker unavailable"))
                } else {
                    StartupOutcome.Started(
                        AutoCloseable {
                            closes++
                            if (failFirstClose && closes == 1) error("temporary stop failure")
                        },
                        tunnel,
                    )
                }
            },
        )
    }

    @Test
    fun `acceptance route is fixed and production validation still rejects partial coverage`() {
        val config = WarpConfParser.parse(WindowsWarpRollbackSmokePlan.profile).getOrThrow()
        val name = "ozero123456789"
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpRoutePlanFactory.create(config, linux = false, interfaceName = name)
        }
        val production = WindowsWarpTunnelServiceBackend(smokePlan = { _, _, _, _ -> null })
        assertThrows(IllegalArgumentException::class.java) {
            production.validateAndBuildPlan(WarpIniBuilder.build(config), name, false, false)
        }
        val acceptance = WindowsWarpTunnelServiceBackend(smokePlan = WindowsWarpRollbackSmokePlan::build)
        val route = acceptance.validateAndBuildPlan(WarpIniBuilder.build(config), name, false, false)
        DesktopWindowsPackageSmoke.requireIsolatedRollbackPlan(route)
        assertEquals(listOf("192.0.2.9/32"), route.addresses)
        assertEquals(null, route.fwmark)
        assertNotNull(WindowsWarpRollbackSmokePlan.build(config, name, false, false))
        val altered = listOf(
            config.copy(allowedIps = listOf("0.0.0.0/0")),
            config.copy(allowedIps = listOf("192.0.2.0/24")),
            config.copy(peerEndpoint = "198.51.100.2:2408"),
            config.copy(interfaceAddressV4 = "192.0.2.10/32"),
            config.copy(dnsServers = listOf("1.1.1.1")),
            config.copy(privateKey = "another-key"),
        )
        altered.forEach { assertNull(WindowsWarpRollbackSmokePlan.build(it, name, false, false)) }
        assertNull(WindowsWarpRollbackSmokePlan.build(config, name, true, false))
        assertNull(WindowsWarpRollbackSmokePlan.build(config, name, false, true))
        assertThrows(IllegalArgumentException::class.java) {
            WindowsWarpRollbackSmokePlan.build(config, "untrusted", false, false)
        }
    }

    @Test
    fun `only the isolated full lease can reach the rollback smoke observer`() {
        val plan = RoutePlan(
            interfaceName = "ozero123456789",
            fwmark = null,
            tunnelRoutes = listOf("192.0.2.77/32"),
            bypassRoutes = listOf("198.51.100.1/32"),
        )
        DesktopWindowsPackageSmoke.requireIsolatedRollbackPlan(plan)
        val invalid = listOf(
            plan.copy(tunnelRoutes = listOf("192.0.2.0/24")) to "isolated",
            plan.copy(bypassRoutes = listOf("198.51.100.2/32")) to "synthetic peer",
            plan.copy(egressOnly = true, tunnelRoutes = emptyList()) to "regular WARP route lease",
            plan.copy(bypassLan = true, tunnelRoutes = DesktopLanRoutePolicy.tunnelRoutes(false)) to
                "regular WARP route lease",
        )
        for ((candidate, reason) in invalid) {
            val failure = assertThrows(IllegalStateException::class.java) {
                DesktopWindowsPackageSmoke.requireIsolatedRollbackPlan(candidate)
            }
            assertTrue(failure.message.orEmpty().contains(reason))
        }
    }

    @Test
    fun `final stop reports both unsuccessful and exceptional cleanup without hiding the rollback failure`() {
        val primary = IllegalArgumentException("snapshot rejected")
        val stopFailure = IllegalStateException("stop interrupted")
        var reports = 0
        val stops = listOf<() -> Boolean>({ false }, { throw stopFailure })
        for (stop in stops) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                DesktopWindowsPackageSmoke.withRollbackCleanup(stop, { reports++ }) {
                    throw primary
                }
            }
            assertSame(primary, failure)
        }
        assertEquals(2, reports)
        assertTrue(primary.suppressed.first().message.orEmpty().contains("final lease cleanup"))
        assertSame(stopFailure, primary.suppressed.last())
    }

    @Test
    fun `reporting failure cannot replace a failed rollback cleanup`() {
        val primary = IllegalArgumentException("snapshot rejected")
        val stopFailure = IllegalStateException("stop interrupted")
        val reporterFailure = IllegalStateException("reporter interrupted")
        val failure = assertThrows(IllegalArgumentException::class.java) {
            DesktopWindowsPackageSmoke.withRollbackCleanup(
                stop = { throw stopFailure },
                reportFailure = { throw reporterFailure },
            ) {
                throw primary
            }
        }
        assertSame(primary, failure)
        assertSame(stopFailure, failure.suppressed.single())
        assertSame(reporterFailure, stopFailure.suppressed.single())
    }

    @Test
    fun `rollback holds the failed lease until routes have been observed then closes once`() {
        val probe = Probe()
        probe.run()
        assertEquals(3, probe.queries)
        assertEquals(1, probe.starts)
        assertEquals(1, probe.closes)
        assertTrue("package:warp-rollback-failure-injected" in probe.stages)
    }

    @Test
    fun `conflicting initial route blocks startup`() {
        val probe = Probe().apply { initial = active }
        val error = assertThrows(IllegalStateException::class.java) { probe.run() }
        assertTrue(error.message.orEmpty().contains("already exist"))
        assertEquals(0, probe.starts)
    }

    @Test
    fun `production failure never counts as injected rollback`() {
        val probe = Probe().apply { startupFailure = true }
        assertThrows(IllegalStateException::class.java) { probe.run() }
        assertTrue("package:warp-rollback-production-start-failed" in probe.stages)
        assertEquals(0, probe.closes)
    }

    @Test
    fun `missing service or tunnel identity still releases the session`() {
        for (probe in listOf(Probe().apply { tunnel = null }, Probe().apply { servicePresent = false })) {
            assertThrows(IllegalStateException::class.java) { probe.run() }
            assertTrue("package:warp-rollback-service-verification-failed" in probe.stages)
            assertEquals(1, probe.closes)
        }
    }

    @Test
    fun `missing active routes leaked routes and surviving services fail independently`() {
        val cases = listOf(
            Probe().apply { active = listOf("198.51.100.1/32|eth") } to "did not install",
            Probe().apply { restored = active } to "did not restore",
            Probe().apply { serviceLeaked = true } to "left its AmneziaWG",
        )
        for ((probe, reason) in cases) {
            val failure = assertThrows(IllegalStateException::class.java) { probe.run() }
            assertTrue(failure.message.orEmpty().contains(reason), failure.message)
            assertEquals(1, probe.closes)
        }
    }

    @Test
    fun `final cleanup retries a failed stop without reporting a successful rollback`() {
        val probe = Probe().apply { failFirstClose = true }
        val failure = assertThrows(IllegalStateException::class.java) { probe.run() }
        assertEquals("The installed WARP connection could not roll back its failed-start lease", failure.message)
        assertEquals(2, probe.closes)
        assertEquals(2, probe.queries)
        assertTrue("package:warp-rollback-phase-stop-failed-start-lease" in probe.stages)
        assertTrue("package:warp-rollback-phase-stopped-state-check" !in probe.stages)
        assertTrue("package:warp-rollback-phase-final-cleanup-failed" !in probe.stages)
    }
}
