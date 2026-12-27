package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.DesktopRoutePlanFactory
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class DesktopVpnControllerStartupCleanupRetryTest {
    @Test
    fun `proxy startup failure never starts tunnel or activates routes`() {
        val events = mutableListOf<String>()
        val fixture = fixture(events) { error("routes must not be activated") }
        val failure = IllegalStateException("proxy startup failed")
        val engine = object : DesktopProxyEngine {
            override val id = "failed-start"
            override fun start(configJson: String): ProxyEngineSession = throw failure
        }

        assertSame(
            failure,
            assertThrows(IllegalStateException::class.java) {
                fixture.controller.connect(engine, "{}", fixture.tunnelConfig, fixture.routePlan, fixture.provider)
            },
        )
        assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
        assertSame(failure, fixture.controller.failure)
        assertEquals(emptyList<String>(), events)
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
    }

    @Test
    fun `failed route cleanup is retried without closing the tunnel resources twice`() {
        val events = mutableListOf<String>()
        var cleanupAttempts = 0
        val cleanupFailure = IllegalStateException("route lease close failed")
        val routeFailure = RouteConfigurationException(
            "route activation failed",
            pendingCleanup = AutoCloseable {
                cleanupAttempts++
                events += "route-cleanup-$cleanupAttempts"
                if (cleanupAttempts == 1) throw cleanupFailure
            },
        )
        val fixture = fixture(events) { throw routeFailure }

        assertSame(
            routeFailure,
            assertThrows(RouteConfigurationException::class.java) {
                fixture.controller.connect(
                    fixture.engine,
                    "{}",
                    fixture.tunnelConfig,
                    fixture.routePlan,
                    fixture.provider,
                )
            },
        )
        assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
        assertEquals(routeFailure, fixture.controller.failure)
        assertEquals(listOf("engine-start", "hev-start", "hev-close", "proxy-close", "route-cleanup-1"), events)
        assertEquals(listOf(cleanupFailure), routeFailure.suppressed.toList())

        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertEquals(
            listOf(
                "engine-start", "hev-start", "hev-close", "proxy-close", "route-cleanup-1", "route-cleanup-2",
            ),
            events,
        )
        assertEquals(2, cleanupAttempts)
        assertEquals(null, fixture.controller.failure)
    }

    @Test
    fun `route activation failure without pending cleanup still releases tunnel and proxy`() {
        val events = mutableListOf<String>()
        val routeFailure = IllegalStateException("route activation rejected")
        val fixture = fixture(events) { throw routeFailure }

        assertSame(
            routeFailure,
            assertThrows(IllegalStateException::class.java) {
                fixture.controller.connect(
                    fixture.engine,
                    "{}",
                    fixture.tunnelConfig,
                    fixture.routePlan,
                    fixture.provider,
                )
            },
        )

        assertEquals(DesktopVpnController.State.FAILED, fixture.controller.state)
        assertEquals(routeFailure, fixture.controller.failure)
        assertEquals(listOf("engine-start", "hev-start", "hev-close", "proxy-close"), events)
        assertEquals(DesktopVpnController.State.STOPPED, fixture.controller.stop())
        assertEquals(null, fixture.controller.failure)
    }

    @Test
    fun `a failed cleanup retry retains only the lease until it is released`() {
        val events = mutableListOf<String>()
        val retryFailure = IllegalStateException("still busy")
        var attempts = 0
        val routeFailure = RouteConfigurationException(
            "route failure",
            pendingCleanup = AutoCloseable {
                attempts++
                if (attempts <= 2) throw retryFailure
            },
        )
        val fixture = fixture(events) { throw routeFailure }
        with(fixture) {
            assertThrows(RouteConfigurationException::class.java) {
                controller.connect(engine, "{}", tunnelConfig, routePlan, provider)
            }
            assertEquals(DesktopVpnController.State.FAILED, controller.stop())
            assertSame(retryFailure, controller.failure?.suppressed?.single())
            assertEquals(DesktopVpnController.State.STOPPED, controller.stop())
            assertEquals(null, controller.failure)
            assertEquals(3, attempts)
            assertEquals(listOf("engine-start", "hev-start", "hev-close", "proxy-close"), events)
        }
    }

    private fun fixture(
        events: MutableList<String>,
        activateRoutes: () -> AutoCloseable,
    ): Fixture {
        val tunnelConfig = HevSocksTunnelConfig(startupGraceMillis = 0)
        val routePlan = DesktopRoutePlanFactory.create(tunnelConfig, listOf("192.0.2.1"))
        val controller = DesktopVpnController(
            routeConfigurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = activateRoutes()
            },
            runtimeIdentityProvider = ::runtimeIdentity,
        )
        val process = object : HevProcessHandle {
            private val exit = CompletableFuture<Int>()
            override val onExit = exit
            override fun isAlive(): Boolean = !exit.isDone
            override fun awaitExit(timeoutMillis: Long): Boolean = false
            override fun exitCodeOrNull(): Int? = null
            override fun close() {
                events += "hev-close"
                exit.complete(0)
            }
        }
        val provider = HevPrivilegedProvider {
            events += "hev-start"
            process
        }
        val engine = object : DesktopProxyEngine {
            override val id = "startup-cleanup-test"
            override fun start(configJson: String): ProxyEngineSession {
                events += "engine-start"
                return ProxyEngineSession("127.0.0.1", 10_801) { events += "proxy-close" }
            }
        }
        return Fixture(controller, engine, tunnelConfig, routePlan, provider)
    }

    private fun runtimeIdentity() = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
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
    )
}
