package ru.ozero.desktop.vpn.core

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.DesktopRoutePlanFactory
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class DesktopVpnControllerLifecycleMatrixTest {
    @Test
    fun `connect marks verified and closes tunnel before route lease`() {
        val events = mutableListOf<String>()
        val fixture = fixture(events)

        assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, fixture.connect())
        assertTrue(fixture.controller.markVerified())
        assertFalse(fixture.controller.markVerified())
        assertEquals(DesktopVpnController.State.VERIFIED, fixture.controller.state)
        assertEquals(1, fixture.routeActivations())

        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertEquals(
            listOf("engine-start", "hev-start", "route-activate", "hev-close", "proxy-close", "route-close"),
            events,
        )
        assertEquals(null, fixture.controller.failure)
        assertEquals(DesktopVpnController.State.STOPPED, fixture.closeAndState())
    }

    @Test
    fun `route plan mismatch is rejected before replacing the active session`() {
        val events = mutableListOf<String>()
        val fixture = fixture(events)
        fixture.connect()
        val mismatched = fixture.routePlan.copy(interfaceName = "ozero-other")

        assertThrows(IllegalArgumentException::class.java) {
            fixture.controller.connect(
                fixture.engine,
                "{}",
                fixture.tunnelConfig,
                mismatched,
                fixture.provider,
            )
        }

        assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, fixture.controller.state)
        assertEquals(1, fixture.engineStarts())
        assertEquals(1, fixture.processStarts())
        assertEquals(listOf("engine-start", "hev-start", "route-activate"), events)
        fixture.controller.stop()
        assertTrue(events.indexOf("hev-close") < events.indexOf("route-close"))
        assertEquals("route-close", events.last())
    }

    @Test
    fun `engine startup failure is retained and stop resets the failed state`() {
        val events = mutableListOf<String>()
        val failure = IllegalStateException("engine did not start")
        val fixture = fixture(events, engineFailure = failure)

        assertSame(failure, assertThrows(IllegalStateException::class.java) { fixture.connect() })
        assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
        assertSame(failure, fixture.controller.failure)
        assertFalse(fixture.controller.markVerified())
        assertEquals(0, fixture.processStarts())

        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertEquals(null, fixture.controller.failure)
        assertEquals(listOf("engine-start"), events)
    }

    @Test
    fun `process that exits before activation releases process and engine exactly once`() {
        val events = mutableListOf<String>()
        val fixture = fixture(events, processInitiallyAlive = false)

        val failure = assertThrows(IOException::class.java) { fixture.connect() }

        assertTrue(failure.message.orEmpty().contains("did not keep HEV running"))
        assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
        assertSame(failure, fixture.controller.failure)
        assertEquals(listOf("engine-start", "hev-start", "hev-close", "proxy-close"), events)
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertEquals(1, fixture.processCloseAttempts())
        assertEquals(1, fixture.proxyCloseAttempts())
    }

    @Test
    fun `engine that exits before route activation releases the newly created tunnel`() {
        val events = mutableListOf<String>()
        val fixture = fixture(events, engineExitsBeforeRouteActivation = true)

        val failure = assertThrows(IllegalStateException::class.java) { fixture.connect() }

        assertTrue(failure.message.orEmpty().contains("Proxy engine exited before route activation"))
        assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
        assertEquals(listOf("engine-start", "hev-start", "hev-close", "proxy-close"), events)
        assertFalse(events.contains("route-activate"))
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
    }

    @Test
    fun `engine that exits during route activation releases tunnel and acquired route lease`() {
        val events = mutableListOf<String>()
        val fixture = fixture(events, engineExitsDuringRouteActivation = true)

        val failure = assertThrows(IllegalStateException::class.java) { fixture.connect() }

        assertTrue(failure.message.orEmpty().contains("Proxy engine exited during route activation"))
        assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
        assertEquals(
            listOf("engine-start", "hev-start", "route-activate", "hev-close", "proxy-close", "route-close"),
            events,
        )
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
    }

    @Test
    fun `failed startup retains ordered cleanup across repeated tunnel and route failures`() {
        val events = mutableListOf<String>()
        val fixture = fixture(
            events,
            processCloseFailures = 2,
            routeCloseFailures = 2,
            engineExitsDuringRouteActivation = true,
        )
        val failure = assertThrows(IllegalStateException::class.java) { fixture.connect() }
        assertTrue(failure.message.orEmpty().contains("Proxy engine exited during route activation"))
        assertEquals(1, failure.suppressed.size)
        assertEquals(listOf("engine-start", "hev-start", "route-activate", "hev-close", "proxy-close"), events)

        assertEquals(DesktopVpnController.State.FAILED, fixture.controller.stop())
        assertFalse("route-close" in events)
        repeat(2) {
            assertEquals(DesktopVpnController.State.FAILED, fixture.controller.stop())
            assertEquals(3, fixture.processCloseAttempts())
            assertEquals(1, fixture.proxyCloseAttempts())
        }
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertEquals(3, events.count { it == "route-close" })
        assertEquals(1, fixture.engineStarts())
        assertEquals(null, fixture.controller.failure)
    }

    @Test
    fun `unexpected process exit fails closed and keeps route lease until stop`() {
        val events = mutableListOf<String>()
        val fixture = fixture(events)
        fixture.connect()

        fixture.processExit.complete(17)

        assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
        assertTrue(fixture.controller.failure?.message.orEmpty().contains("HEV process exited unexpectedly"))
        assertFalse(fixture.controller.markVerified())
        assertFalse(events.contains("route-close"))
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertTrue(events.indexOf("hev-close") < events.indexOf("route-close"))
        assertEquals("route-close", events.last())
    }

    @Test
    fun `Linux helper reader can publish an exit before the explicit Stop response`() {
        val response = CountDownLatch(1)
        val fixture = fixture(
            mutableListOf(),
            asyncProcessObservation = true,
            beforeProcessClose = { exit ->
                Thread({
                    exit.complete(17)
                    response.countDown()
                }, "synthetic-broker-reader").apply { isDaemon = true }.start()
                check(response.await(1, TimeUnit.SECONDS)) { "The helper response reader was blocked by Stop" }
            },
        )
        fixture.connect()
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertTrue(response.await(2, TimeUnit.SECONDS))
        assertEquals(1, fixture.proxyCloseAttempts())
        assertEquals("route-close", fixture.events.last())
    }

    @Test
    fun `stale exit from a previous generation cannot fail the replacement session`() {
        val events = mutableListOf<String>()
        val fixture = fixture(events, processCount = 2)
        fixture.connect()
        val staleExit = fixture.processExit
        fixture.controller.stop()
        fixture.connect()

        staleExit.completeExceptionally(IllegalStateException("old HEV wait failed"))

        assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, fixture.controller.state)
        assertEquals(null, fixture.controller.failure)
        assertTrue(fixture.controller.markVerified())
        fixture.controller.stop()
    }

    @Test
    fun `route cleanup stays pending when tunnel close fails and succeeds on retry`() {
        val events = mutableListOf<String>()
        val fixture = fixture(events, processCloseFailures = 1)
        fixture.connect()

        assertEquals(DesktopVpnController.State.FAILED, fixture.controller.stop())
        assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
        assertFalse(events.contains("route-close"))

        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertEquals(2, fixture.processCloseAttempts())
        assertEquals(1, fixture.proxyCloseAttempts())
        assertEquals(1, events.count { it == "route-close" })
    }

    @ParameterizedTest(name = "verified={0}, HEV retries={1}, route retries={2}, stale signal={3}")
    @MethodSource("reconnectCases")
    fun `replacement admission waits for successful teardown and ignores late exit from the old generation`(
        verified: Boolean,
        processRetries: Int,
        routeRetries: Int,
        exceptional: Boolean,
    ) {
        val events = mutableListOf<String>()
        val fixture = fixture(
            events,
            processCount = 2,
            processCloseFailures = processRetries,
            routeCloseFailures = routeRetries,
        )
        val controller = fixture.controller
        assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, fixture.connect())
        if (verified) assertTrue(controller.markVerified())
        repeat(processRetries + routeRetries) { attempt ->
            val failure = assertThrows(IllegalStateException::class.java) { fixture.connect() }
            assertSame(controller.failure, failure.cause)
            assertEquals(DesktopVpnController.State.FAILED, controller.state)
            assertFalse(controller.markVerified())
            assertEquals(1, fixture.engineStarts())
            assertEquals(1, fixture.processStarts())
            assertEquals(1, fixture.routeActivations())
            assertEquals(1, fixture.proxyCloseAttempts())
            assertEquals((attempt + 1 - processRetries).coerceAtLeast(0), events.count { it == "route-close" })
        }

        assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, fixture.connect())
        assertEquals(2, fixture.engineStarts())
        assertEquals(2, fixture.processStarts())
        assertEquals(2, fixture.routeActivations())
        assertEquals(processRetries + 1, fixture.processCloseAttempts())
        assertEquals(routeRetries + 1, events.count { it == "route-close" })
        assertTrue(controller.markVerified())
        if (exceptional) {
            fixture.processExit.completeExceptionally(IOException("old process"))
        } else {
            fixture.processExit.complete(23)
        }
        assertEquals(DesktopVpnController.State.VERIFIED, controller.state)
        assertEquals(null, controller.failure)
        assertEquals(DesktopVpnController.State.STOPPED, controller.stop())
        assertEquals(2, fixture.proxyCloseAttempts())
        assertEquals(processRetries + 2, fixture.processCloseAttempts())
        assertEquals(routeRetries + 2, events.count { it == "route-close" })
    }

    companion object {
        @JvmStatic
        fun reconnectCases() = listOf(false, true).flatMap { verified ->
            (0..2).flatMap { process ->
                (0..2).flatMap { route ->
                    listOf(false, true).map { exceptional -> Arguments.of(verified, process, route, exceptional) }
                }
            }
        }
    }

    @Test
    fun `public proxy connection adapter forwards verification and owns controller teardown`() {
        val events = mutableListOf<String>()
        val fixture = fixture(events)
        val connection = DesktopProxyConnection(fixture.controller, fixture.tunnelConfig, fixture.provider)
        connection.use {
            assertFalse(it.markVerified())
            val outcome = it.connectWithOutcome(fixture.engine, "{}", listOf("192.0.2.1"), ipv6Enabled = false)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, outcome.get(5, TimeUnit.SECONDS))
            assertTrue(it.markVerified())
            assertEquals(DesktopVpnController.State.VERIFIED, fixture.controller.state)
            fixture.processExit.complete(5)
            val failed = it.snapshot()
            assertEquals(DesktopVpnController.State.FAILED, failed.state)
            assertTrue(failed.errorMessage.orEmpty().contains("с ошибкой"))
        }
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.state)
        assertEquals(1, fixture.processCloseAttempts())
        assertEquals(1, fixture.proxyCloseAttempts())
        assertEquals("route-close", events.last())
    }

    private fun fixture(
        events: MutableList<String>,
        engineFailure: Throwable? = null,
        processInitiallyAlive: Boolean = true,
        processCloseFailures: Int = 0,
        processCount: Int = 1,
        routeCloseFailures: Int = 0,
        engineExitsBeforeRouteActivation: Boolean = false,
        engineExitsDuringRouteActivation: Boolean = false,
        asyncProcessObservation: Boolean = false,
        beforeProcessClose: (CompletableFuture<Int>) -> Unit = {},
    ): Fixture {
        val tunnelConfig = HevSocksTunnelConfig(startupGraceMillis = 0)
        val routePlan = DesktopRoutePlanFactory.create(tunnelConfig, listOf("192.0.2.1"))
        var routeActivations = 0
        var routeCloseAttempts = 0
        val engineExit = if (engineExitsBeforeRouteActivation || engineExitsDuringRouteActivation) {
            CompletableFuture<Int>()
        } else {
            null
        }
        val controller = DesktopVpnController(
            routeConfigurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    routeActivations++
                    events += "route-activate"
                    if (engineExitsDuringRouteActivation) {
                        engineExit?.completeExceptionally(
                            IllegalStateException("engine exited during route activation"),
                        )
                    }
                    return AutoCloseable {
                        events += "route-close"
                        if (++routeCloseAttempts <= routeCloseFailures) throw IOException("route cleanup pending")
                    }
                }
            },
            runtimeIdentityProvider = ::runtimeIdentity,
        )
        var engineStarts = 0
        var proxyCloseAttempts = 0
        val engine = object : DesktopProxyEngine {
            override val id = "controller-lifecycle-test"

            override fun start(configJson: String): ProxyEngineSession {
                engineStarts++
                events += "engine-start"
                engineFailure?.let { throw it }
                if (engineExitsBeforeRouteActivation) {
                    engineExit?.completeExceptionally(IllegalStateException("engine exited"))
                }
                return ProxyEngineSession("127.0.0.1", 10_801, onExit = engineExit) {
                    proxyCloseAttempts++
                    events += "proxy-close"
                }
            }
        }
        val tunnel = LifecycleTunnelProcesses(
            events,
            processCount,
            processInitiallyAlive,
            processCloseFailures,
            asyncProcessObservation,
            beforeProcessClose,
        )
        return Fixture(
            controller = controller,
            engine = engine,
            tunnelConfig = tunnelConfig,
            routePlan = routePlan,
            provider = tunnel.provider,
            processExit = tunnel.firstExitSignal,
            events = events,
            routeActivations = { routeActivations },
            engineStarts = { engineStarts },
            processStarts = { tunnel.starts },
            processCloseAttempts = { tunnel.closeAttempts },
            proxyCloseAttempts = { proxyCloseAttempts },
        )
    }

    private class LifecycleTunnelProcesses(
        events: MutableList<String>,
        processCount: Int,
        processInitiallyAlive: Boolean,
        processCloseFailures: Int,
        asyncProcessObservation: Boolean,
        beforeProcessClose: (CompletableFuture<Int>) -> Unit,
    ) {
        var starts = 0
            private set
        var closeAttempts = 0
            private set
        private val processExitSignals = List(processCount) { CompletableFuture<Int>() }
        val firstExitSignal: CompletableFuture<Int>
            get() = processExitSignals.first()
        private val processes = List(processCount) { index ->
            object : HevProcessHandle {
                override val onExit = processExitSignals[index]
                private var alive = processInitiallyAlive

                override fun isAlive(): Boolean = alive

                override fun observeExit(action: () -> Unit) {
                    if (asyncProcessObservation) {
                        onExit.whenCompleteAsync { _, _ -> action() }
                    } else {
                        super.observeExit(action)
                    }
                }

                override fun awaitExit(timeoutMillis: Long): Boolean = false

                override fun exitCodeOrNull(): Int? = onExit.getNow(null)

                override fun close() {
                    closeAttempts++
                    events += "hev-close"
                    if (closeAttempts <= processCloseFailures) {
                        throw IllegalStateException("temporary tunnel close failure $index")
                    }
                    beforeProcessClose(onExit)
                    alive = false
                }
            }
        }
        val provider = HevPrivilegedProvider {
            events += "hev-start"
            processes[starts++]
        }
    }

    private fun runtimeIdentity(): HevRuntimeIdentity =
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            HevRuntimeIdentity(
                version = "2.20.0",
                platform = HevRuntimePlatform.WINDOWS_X86_64,
                executableSha256 = "0".repeat(64),
                wintunDllSha256 = "1".repeat(64),
            )
        } else {
            HevRuntimeIdentity(
                version = "2.20.0-ozero.1",
                platform = HevRuntimePlatform.LINUX_X86_64,
                executableSha256 = "0".repeat(64),
                wintunDllSha256 = null,
            )
        }

    private data class Fixture(
        val controller: DesktopVpnController,
        val engine: DesktopProxyEngine,
        val tunnelConfig: HevSocksTunnelConfig,
        val routePlan: RoutePlan,
        val provider: HevPrivilegedProvider,
        val processExit: CompletableFuture<Int>,
        val events: MutableList<String>,
        val routeActivations: () -> Int,
        val engineStarts: () -> Int,
        val processStarts: () -> Int,
        val processCloseAttempts: () -> Int,
        val proxyCloseAttempts: () -> Int,
    ) {
        fun connect() = controller.connect(engine, "{}", tunnelConfig, routePlan, provider)

        fun closeAndState(): DesktopVpnController.State {
            controller.close()
            return controller.state
        }
    }
}
