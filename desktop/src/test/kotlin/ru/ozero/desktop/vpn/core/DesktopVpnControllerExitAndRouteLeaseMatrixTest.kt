package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.DesktopRoutePlanFactory
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class DesktopVpnControllerExitAndRouteLeaseMatrixTest {
    @Test
    fun `verification cannot race past engine death while controller notification is queued`() {
        val notifications = ArrayDeque<Runnable>()
        val signal = object : CompletableFuture<Int>() {
            var registrations = 0
            override fun whenComplete(
                action: java.util.function.BiConsumer<in Int, in Throwable>,
            ): CompletableFuture<Int> {
                if (++registrations == 1) return super.whenComplete(action)
                return super.whenCompleteAsync(action, notifications::addLast)
            }
        }
        val fixture = fixture(engineExit = signal)
        fixture.controller.use { controller ->
            fixture.connect()
            signal.complete(9)
            assertFalse(controller.markVerified())
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, controller.state)
            notifications.removeFirst().run()
            assertEquals(DesktopVpnController.State.FAILED, controller.state)
            val cause = controller.failure
            fixture.processExit.complete(5)
            assertSame(cause, controller.failure)
            assertEquals(0, fixture.routeCloseCalls)
        }
        assertEquals(1, fixture.routeCloseCalls)
    }

    @Test
    fun `HEV death before or during activation unwinds only the resources already acquired`() {
        for (phase in listOf("before", "during")) {
            var alive = true
            val fixture = fixture(
                processAlive = { alive },
                onActivate = { alive = false },
            )
            val provider = HevPrivilegedProvider { request ->
                val handle = fixture.provider.start(request)
                object : HevProcessHandle by handle {
                    override val onExit: CompletionStage<Int>
                        get() {
                            if (phase == "before") alive = false
                            return handle.onExit
                        }
                }
            }
            val failure = assertThrows(IllegalStateException::class.java) {
                fixture.controller.connect(fixture.engine, "{}", fixture.tunnelConfig, fixture.routePlan, provider)
            }
            assertEquals("HEV process exited $phase route activation", failure.message)
            assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
            assertEquals(if (phase == "during") 1 else 0, fixture.routeCloseCalls)
            assertEquals(1, fixture.events.count { it == "hev-close" })
            assertEquals(1, fixture.events.count { it == "proxy-close" })
            assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        }
    }

    @Test
    fun `verification refuses a dead process even before its exit future completes`() {
        var alive = true
        val fixture = fixture(processAlive = { alive })
        fixture.controller.use {
            fixture.connect()
            alive = false
            assertFalse(fixture.processExit.isDone)
            assertFalse(it.markVerified())
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, it.state)
            assertEquals(0, fixture.routeCloseCalls)
        }
        assertEquals(1, fixture.routeCloseCalls)
    }

    @Test
    fun `exit listener registration failure after activation unpublishes the session and closes routes once`() {
        val failure = IllegalStateException("listener unavailable")
        val exit = object : CompletableFuture<Int>() {
            var registrations = 0
            override fun whenComplete(
                action: java.util.function.BiConsumer<in Int, in Throwable>,
            ): CompletableFuture<Int> {
                if (++registrations == 2) throw failure
                return super.whenComplete(action)
            }
        }
        val fixture = fixture(exitSignal = exit)
        assertSame(failure, assertThrows(IllegalStateException::class.java) { fixture.connect() })
        assertFalse(fixture.controller.markVerified())
        assertEquals(1, fixture.routeCloseCalls)
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertEquals(1, fixture.routeCloseCalls)
    }

    @Test
    fun `shared activation and proxy shutdown failure is retained for retry without self suppression`() {
        val failure = IllegalStateException("runtime unavailable")
        var attempts = 0
        val fixture = fixture(
            onActivate = { throw failure },
            onProxyClose = { if (++attempts <= 2) throw failure },
        )
        assertSame(failure, assertThrows(IllegalStateException::class.java) { fixture.connect() })
        assertTrue(failure.suppressed.isEmpty())
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertEquals(3, attempts)
        assertEquals(0, fixture.routeCloseCalls)
    }

    @Test
    fun `engine exit after verification retains route lease until explicit stop`() {
        val fixture = fixture()
        try {
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, fixture.connect())
            assertTrue(fixture.controller.markVerified())

            fixture.engineExit.completeExceptionally(IllegalStateException("engine wait failed"))

            assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
            assertTrue(fixture.controller.failure?.message.orEmpty().contains("engine wait failed"))
            assertEquals(0, fixture.routeCloseCalls)
            assertFalse(fixture.controller.markVerified())
            assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
            assertEquals(1, fixture.routeCloseCalls)
            assertEquals(
                listOf("engine", "hev", "routes", "hev-close", "proxy-close", "routes-close-1"),
                fixture.events,
            )
        } finally {
            fixture.controller.close()
        }
    }

    @Test
    fun `route lease close failure keeps failed session available for cleanup retry`() {
        val fixture = fixture(routeCloseFailures = 1)
        try {
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, fixture.connect())

            assertEquals(DesktopVpnController.State.FAILED, fixture.controller.stop())
            assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
            assertSame(fixture.routeFailure, fixture.controller.failure)
            assertEquals(
                listOf("engine", "hev", "routes", "hev-close", "proxy-close", "routes-close-1"),
                fixture.events,
            )

            assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
            assertEquals(2, fixture.routeCloseCalls)
            assertEquals("routes-close-2", fixture.events.last())
            assertEquals(null, fixture.controller.failure)
        } finally {
            fixture.controller.close()
        }
    }

    @Test
    fun `interface and mtu route plan mismatches are rejected before stopping an active session`() {
        val fixture = fixture()
        try {
            fixture.connect()

            val wrongInterface = fixture.routePlan.copy(interfaceName = "ozero-other")
            val interfaceFailure = assertThrows(IllegalArgumentException::class.java) {
                fixture.controller.connect(
                    fixture.engine,
                    "{}",
                    fixture.tunnelConfig,
                    wrongInterface,
                    fixture.provider,
                )
            }
            val wrongMtu = fixture.routePlan.copy(mtu = fixture.routePlan.mtu + 1)
            val mtuFailure = assertThrows(IllegalArgumentException::class.java) {
                fixture.controller.connect(
                    fixture.engine,
                    "{}",
                    fixture.tunnelConfig,
                    wrongMtu,
                    fixture.provider,
                )
            }

            assertTrue(interfaceFailure.message.orEmpty().contains("interface"))
            assertTrue(mtuFailure.message.orEmpty().contains("MTU"))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, fixture.controller.state)
            assertEquals(1, fixture.engineStarts)
            assertEquals(1, fixture.hevStarts)
            assertEquals(0, fixture.routeCloseCalls)
        } finally {
            fixture.controller.stop()
        }
    }

    private fun fixture(
        routeCloseFailures: Int = 0,
        processAlive: () -> Boolean = { true },
        exitSignal: CompletableFuture<Int> = CompletableFuture(),
        engineExit: CompletableFuture<Int> = CompletableFuture(),
        onProxyClose: () -> Unit = {},
        onActivate: () -> Unit = {},
    ): Fixture {
        val events = mutableListOf<String>()
        var routeCloseCalls = 0
        var engineStarts = 0
        var hevStarts = 0
        val routeFailure = IllegalStateException("temporary route close failure")
        val tunnelConfig = HevSocksTunnelConfig(startupGraceMillis = 0)
        val routePlan = DesktopRoutePlanFactory.create(tunnelConfig, listOf("192.0.2.1"))
        val processExit = exitSignal
        val controller = DesktopVpnController(
            routeConfigurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "routes"
                    onActivate()
                    return AutoCloseable {
                        routeCloseCalls++
                        events += "routes-close-$routeCloseCalls"
                        if (routeCloseCalls <= routeCloseFailures) throw routeFailure
                    }
                }
            },
            runtimeIdentityProvider = ::runtimeIdentity,
        )
        val engine = object : DesktopProxyEngine {
            override val id = "exit-route-lease-matrix"

            override fun start(configJson: String): ProxyEngineSession {
                engineStarts++
                events += "engine"
                return ProxyEngineSession("127.0.0.1", 10_801, onExit = engineExit) {
                    events += "proxy-close"
                    onProxyClose()
                }
            }
        }
        val provider = HevPrivilegedProvider {
            hevStarts++
            events += "hev"
            object : HevProcessHandle {
                override val onExit: CompletionStage<Int> = processExit
                private var alive = true

                override fun isAlive(): Boolean = alive && processAlive()
                override fun awaitExit(timeoutMillis: Long): Boolean = false
                override fun exitCodeOrNull(): Int? = null
                override fun close() {
                    events += "hev-close"
                    alive = false
                    processExit.complete(0)
                }
            }
        }
        return Fixture(
            controller,
            engine,
            tunnelConfig,
            routePlan,
            provider,
            processExit,
            engineExit,
            events,
            routeFailure,
            { routeCloseCalls },
            { engineStarts },
            { hevStarts },
        )
    }

    private fun runtimeIdentity(): HevRuntimeIdentity =
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            HevRuntimeIdentity("2.20.0", HevRuntimePlatform.WINDOWS_X86_64, "0".repeat(64), "1".repeat(64))
        } else {
            HevRuntimeIdentity("2.20.0-ozero.1", HevRuntimePlatform.LINUX_X86_64, "0".repeat(64), null)
        }

    private data class Fixture(
        val controller: DesktopVpnController,
        val engine: DesktopProxyEngine,
        val tunnelConfig: HevSocksTunnelConfig,
        val routePlan: RoutePlan,
        val provider: HevPrivilegedProvider,
        val processExit: CompletableFuture<Int>,
        val engineExit: CompletableFuture<Int>,
        val events: MutableList<String>,
        val routeFailure: Throwable,
        private val routeCloseCount: () -> Int,
        private val engineStartCount: () -> Int,
        private val hevStartCount: () -> Int,
    ) {
        val routeCloseCalls: Int get() = routeCloseCount()
        val engineStarts: Int get() = engineStartCount()
        val hevStarts: Int get() = hevStartCount()

        fun connect() = controller.connect(engine, "{}", tunnelConfig, routePlan, provider)
    }
}
