package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkTunnelFactory
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction

internal class MainEngineStarterOwnershipTest : MainOrchestrationFixture() {
    @Test
    fun `missing egress target reports only confirmed cleanup`() {
        for (engine in listOf("WARP", "FPTN")) {
            var calls = 0
            val cleaned = missingEgressTargetOutcome(engine) {
                calls++
                true
            }
            val retained = missingEgressTargetOutcome(engine) {
                calls++
                false
            }
            val failed = missingEgressTargetOutcome(engine) {
                calls++
                throw IOException("cleanup failed")
            }
            assertEquals(3, calls)
            assertTrue(cleaned.cleanupComplete)
            assertFalse(retained.cleanupComplete)
            assertFalse(failed.cleanupComplete)
        }
    }

    @Test
    fun `prepared target transfers ownership only while the attempt remains active`() {
        val active = DesktopEngineSwitch.Cancellation("WARP")
        var closed = 0
        var starts = 0
        val target = AutoCloseable { closed++ }
        val expected = CompletableFuture.completedFuture<DesktopProxyConnection.StartOutcome>(
            DesktopProxyConnection.StartOutcome.Started,
        )
        val result = startPreparedDesktopTarget(active, target) {
            starts++
            expected
        }
        assertEquals(DesktopEngineStartOutcome.Started, result.get(5, TimeUnit.SECONDS))
        assertEquals(1, starts)
        assertEquals(0, closed)

        val cancelled = DesktopEngineSwitch.Cancellation("FPTN")
        cancelled.cancel()
        val outcome = startPreparedDesktopTarget(cancelled, target) {
            starts++
            expected
        }.get(5, TimeUnit.SECONDS)
        assertEquals(DesktopEngineStartOutcome.Cancelled, outcome)
        assertEquals(1, starts)
        assertEquals(1, closed)
        assertTrue(cancelled.cancelledStartupCleaned)
    }

    @Test
    fun `a cancelled policy result alone cannot authorize handover restoration`() {
        val owner = DesktopEngineSwitch.Cancellation("WARP")
        val result = startPreparedDesktopTarget(owner, AutoCloseable { error("Policy owns the lease") }) {
            CompletableFuture.completedFuture(DesktopProxyConnection.StartOutcome.Cancelled)
        }.get(5, TimeUnit.SECONDS)
        assertEquals(DesktopEngineStartOutcome.Cancelled, result)
        assertFalse(owner.cancelledStartupCleaned)
    }

    @Test
    fun `cancelled prepared target reports incomplete cleanup`() {
        val cancelled = DesktopEngineSwitch.Cancellation("URNETWORK")
        cancelled.cancel()
        val result = startPreparedDesktopTarget(cancelled, AutoCloseable { throw IOException("still busy") }) {
            error("Cancelled target must not start")
        }.get(5, TimeUnit.SECONDS)
        assertFalse(cancelled.cancelledStartupCleaned)
        assertTrue(result is DesktopEngineStartOutcome.Failed)
        assertFalse((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
    }

    @Test
    fun `cancelled target with asynchronous cleanup remains pending`() {
        val cancelled = DesktopEngineSwitch.Cancellation("FPTN")
        cancelled.cancel()
        var closed = false
        val result = startPreparedDesktopTarget(
            cancelled,
            AutoCloseable { closed = true },
            cleanupComplete = { false },
        ) { error("Cancelled target must not start") }.get(5, TimeUnit.SECONDS)
        assertTrue(closed)
        assertFalse(cancelled.cancelledStartupCleaned)
        assertTrue(result is DesktopEngineStartOutcome.Failed)
        assertFalse((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
    }

    @Test
    fun `rejected policy start cannot report complete while egress cleanup is pending`() {
        val active = DesktopEngineSwitch.Cancellation("FPTN")
        var closed = false
        val result = startPreparedDesktopTarget(
            active,
            AutoCloseable { closed = true },
            cleanupComplete = { false },
        ) { CompletableFuture.completedFuture(DesktopProxyConnection.StartOutcome.Rejected) }
            .get(5, TimeUnit.SECONDS)
        assertTrue(closed)
        assertTrue(result is DesktopEngineStartOutcome.Failed)
        assertFalse((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
    }

    @Test
    fun `cancelled URnetwork attempt never prepares a tunnel`() {
        var opens = 0
        val host = UrnetworkDesktopHostAdapter(
            storageDirectory = home.resolve("urnetwork-cancelled"),
            appVersion = "desktop-test",
            routeConfigurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("Routes must not be activated")
            },
            tunnelFactory = UrnetworkTunnelFactory {
                opens++
                throw IOException("Tunnel must not open")
            },
            endpointResolver = { error("Endpoint resolution must not run") },
        )
        val cancellation = DesktopEngineSwitch.Cancellation("URNETWORK")
        cancellation.cancel()
        DesktopAppTestFixture(home, urNetworkConnection = UrnetworkDesktopConnection(host)).use { fixture ->
            val state = fixture.contentState()
            state.userPreferences = state.userPreferences.copy(urNetworkTermsAccepted = true)
            val outcome = state.startIdleDesktopEngineAttempt("URNETWORK", false, null, cancellation)
                .get(5, TimeUnit.SECONDS)
            assertEquals(DesktopEngineStartOutcome.Cancelled, outcome)
            assertEquals(0, opens)
            assertNull(state.policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `failed URnetwork preparation leaves no policy or retained resources and can be retried`() {
        var opens = 0
        val routes = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = error("Routes must not be activated")
        }
        val host = UrnetworkDesktopHostAdapter(
            storageDirectory = home.resolve("urnetwork"),
            appVersion = "desktop-test",
            routeConfigurator = routes,
            tunnelFactory = UrnetworkTunnelFactory {
                opens++
                throw IOException("Tunnel unavailable")
            },
            endpointResolver = { error("Endpoint resolution must not run") },
        )
        val connection = UrnetworkDesktopConnection(host)
        DesktopAppTestFixture(home, urNetworkConnection = connection).use { fixture ->
            val state = fixture.contentState()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            state.coroutineScope = scope
            try {
                state.userPreferences = state.userPreferences.copy(
                    urNetworkTermsAccepted = true, ipv6Enabled = false, manualEngineId = "URNETWORK",
                )
                repeat(2) {
                    val outcome = state.startIdleDesktopEngine("URNETWORK", false, null).get(5, TimeUnit.SECONDS)
                    assertTrue(outcome is DesktopEngineStartOutcome.Failed)
                    assertTrue((outcome as DesktopEngineStartOutcome.Failed).cleanupComplete)
                    assertNull(state.policyRuntime.currentPolicySession)
                    assertFalse(connection.snapshot().cleanupPending)
                    assertEquals(UrnetworkDesktopConnection.State.FAILED, connection.snapshot().state)
                    assertTrue(connection.snapshot().failure?.isNotBlank() == true)
                    // Completion schedules UI publication; observe the UI only after its prior events.
                    SwingUtilities.invokeAndWait {
                        assertEquals(connection.snapshot(), state.urNetworkSnapshot)
                        state.finishDesktopConnect(
                            DesktopAutoConnectCoordinator.Result.Exhausted("preparation failed", true),
                            null,
                            "URNETWORK",
                            listOf("URNETWORK"),
                        )
                        assertEquals(
                            DesktopPowerAction.START,
                            state.homeModel(DesktopHomeAccess.Standard, null).powerAction(),
                        )
                    }
                }
            } finally {
                scope.cancel()
            }
        }
        val linux = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
        assertEquals(if (linux) 0 else 2, opens)
    }

    @Test
    fun `active owner includes pending and failed sessions until their cleanup completes`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            with(state) {
                val warpStopped = warpConnectionSnapshot
                val fptnStopped = fptnSnapshot
                val urStopped = urNetworkSnapshot
                assertNull(activeEngineId)
                urNetworkSnapshot = urStopped.copy(state = UrnetworkDesktopConnection.State.FAILED)
                assertEquals("URNETWORK", activeEngineId)
                byeDpiState = State.STOPPING
                assertEquals("BYEDPI", activeEngineId)
                fptnSnapshot = fptnStopped.copy(state = State.FAILED)
                assertEquals("FPTN", activeEngineId)
                warpConnectionSnapshot = warpStopped.copy(sessionPresent = true)
                assertEquals("WARP", activeEngineId)
                warpConnectionSnapshot = warpStopped.copy(operationPending = true)
                assertEquals("WARP", activeEngineId)
                connectionSnapshot = connectionSnapshot.copy(state = State.STARTING)
                assertEquals("SINGBOX", activeEngineId)
                proxyConnectionSnapshot = proxyConnectionSnapshot.copy(
                    state = State.STOPPING,
                    engineId = "byedpi-singbox",
                )
                assertEquals("BYEDPI", activeEngineId)
                proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.STOPPED)
                connectionSnapshot = connectionSnapshot.copy(state = State.STOPPED)
                warpConnectionSnapshot = warpStopped
                fptnSnapshot = fptnStopped
                byeDpiState = State.STOPPED
                urNetworkSnapshot = urStopped
                assertNull(activeEngineId)
            }
        }
    }

    @Test
    fun `handover always requires system VPN while standalone ByeDPI depends on Linux capability`() {
        for (linux in listOf(false, true)) {
            for (available in listOf(false, true)) {
                assertTrue(requiresDesktopSystemVpn("WARP", "warp", linux, available))
                assertTrue(requiresDesktopSystemVpn("BYEDPI", "byedpi-singbox", linux, available))
                assertEquals(linux && available, requiresDesktopSystemVpn("BYEDPI", null, linux, available))
                assertFalse(requiresDesktopSystemVpn("WARP", null, linux, available))
            }
        }
    }

    @Test
    fun `Windows standalone WARP accepts only the default full tunnel policy`() {
        assertTrue(isWindowsStandaloneWarpConfig(RoutingConfig()))
        assertFalse(isWindowsStandaloneWarpConfig(RoutingConfig(finalAction = RoutingGroupAction.Direct)))
        assertFalse(isWindowsStandaloneWarpConfig(RoutingConfig(finalAction = RoutingGroupAction.Block)))
        assertFalse(isWindowsStandaloneWarpConfig(RoutingConfig(dnsProvider = DnsProvider.CLOUDFLARE)))
        assertTrue(
            requiresDesktopSystemVpn(
                "WARP",
                null,
                linux = false,
                byeDpiFullTunnelAvailable = false,
                windowsStandaloneWarp = true,
            ),
        )
    }
}
