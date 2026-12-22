package ru.ozero.desktop.vpn.linux

import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class LinuxDesktopVpnRuntimeLifecycleTest {
    @Test
    fun `engine factory failure is retained and can be reset by stop`() {
        assumeLinuxX64()
        val failure = IllegalStateException("engine unavailable")
        val runtime = LinuxDesktopVpnRuntime(engineFactory = { throw failure })

        val thrown = assertThrows(IllegalStateException::class.java) {
            runtime.connect("byedpi", "{}")
        }

        assertSame(failure, thrown)
        assertSame(failure, runtime.failure)
        assertEquals(DesktopVpnController.State.FAILED, runtime.state)
        assertNull(runtime.selectedEngineId)
        assertEquals(DesktopVpnController.State.STOPPED, runtime.stop())
        assertNull(runtime.failure)
        runtime.close()
    }

    @Test
    fun `verification is rejected before a tunnel becomes active`() {
        val runtime = LinuxDesktopVpnRuntime()

        assertFalse(runtime.markVerified())
        assertEquals(DesktopVpnController.State.STOPPED, runtime.state)
        runtime.close()
    }

    @Test
    fun `successful connect verifies tunnel and stops process routes proxy and engine in order`() {
        assumeLinuxX64()
        val events = mutableListOf<String>()
        val fixture = fixture(events)

        assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, fixture.runtime.connect("fptn", "{}"))
        assertEquals("fptn", fixture.runtime.selectedEngineId)
        assertTrue(fixture.runtime.markVerified())
        assertEquals(DesktopVpnController.State.VERIFIED, fixture.runtime.state)
        assertFalse(fixture.runtime.markVerified())

        assertEquals(DesktopVpnController.State.STOPPED, fixture.runtime.stop())
        assertEquals(DesktopVpnController.State.STOPPED, fixture.runtime.stop())
        assertNull(fixture.runtime.selectedEngineId)
        assertNull(fixture.runtime.failure)
        assertTrue(fixture.runtime.startupCleanupComplete)
        assertEquals(
            listOf(
                "engine-start", "hev-start", "route-activate", "hev-close", "proxy-close", "route-close",
                "engine-close",
            ),
            events,
        )
        fixture.runtime.close()
    }

    @Test
    fun `engine close failure leaves runtime failed and a later stop retries engine cleanup`() {
        assumeLinuxX64()
        val events = mutableListOf<String>()
        var engineCloseAttempts = 0
        val fixture = fixture(events) {
            engineCloseAttempts++
            events += "engine-close-$engineCloseAttempts"
            if (engineCloseAttempts == 1) error("transient engine close failure")
        }

        fixture.runtime.connect("fptn", "{}")
        assertEquals(DesktopVpnController.State.FAILED, fixture.runtime.stop())
        assertEquals("transient engine close failure", fixture.runtime.failure?.message)
        assertFalse(fixture.runtime.startupCleanupComplete)

        assertEquals(DesktopVpnController.State.STOPPED, fixture.runtime.stop())
        assertNull(fixture.runtime.failure)
        assertTrue(fixture.runtime.startupCleanupComplete)
        assertEquals(2, engineCloseAttempts)
        assertEquals(
            listOf(
                "engine-start", "hev-start", "route-activate", "hev-close", "proxy-close", "route-close",
                "engine-close-1", "engine-close-2",
            ),
            events,
        )
        fixture.runtime.close()
    }

    @Test
    fun `non closeable engine still releases its session on stop`() {
        assumeLinuxX64()
        val events = mutableListOf<String>()
        val fixture = fixture(events, closeableEngine = false)

        fixture.runtime.connect("fptn", "{}")
        assertEquals(DesktopVpnController.State.STOPPED, fixture.runtime.stop())
        assertTrue(fixture.runtime.startupCleanupComplete)
        assertEquals(
            listOf("engine-start", "hev-start", "route-activate", "hev-close", "proxy-close", "route-close"),
            events,
        )
        fixture.runtime.close()
    }

    @Test
    fun `non closeable engine releases its session when publication fails`() {
        assumeLinuxX64()
        val events = mutableListOf<String>()
        val failure = IllegalStateException("publication failed")
        val fixture = fixture(events, closeableEngine = false, afterConnect = { throw failure })

        assertSame(failure, assertThrows(IllegalStateException::class.java) { fixture.runtime.connect("fptn", "{}") })
        assertSame(failure, fixture.runtime.failure)
        assertEquals(DesktopVpnController.State.FAILED, fixture.runtime.state)
        assertNull(fixture.runtime.selectedEngineId)
        assertTrue(fixture.runtime.startupCleanupComplete)
        assertEquals(
            listOf("engine-start", "hev-start", "route-activate", "hev-close", "proxy-close", "route-close"),
            events,
        )
        assertEquals(DesktopVpnController.State.STOPPED, fixture.runtime.stop())
        fixture.runtime.close()
    }

    @Test
    fun `disabling IPv6 removes its address and routes from the activated lease`() {
        assumeLinuxX64()
        val events = mutableListOf<String>()
        val plans = mutableListOf<RoutePlan>()
        val fixture = fixture(events, capturePlan = { plans += it })

        assertEquals(
            DesktopVpnController.State.ACTIVE_UNVERIFIED,
            fixture.runtime.connect("fptn", "{}", ipv6Enabled = false),
        )
        val ipv4 = plans.single()
        assertEquals(listOf("198.18.0.1/32"), ipv4.addresses)
        assertEquals(listOf("0.0.0.0/1", "128.0.0.0/1"), ipv4.tunnelRoutes)
        assertEquals(DesktopVpnController.State.STOPPED, fixture.runtime.stop())

        assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, fixture.runtime.connect("fptn", "{}"))
        val dualStack = plans.last()
        assertEquals(listOf("198.18.0.1/32", "fc00::1/128"), dualStack.addresses)
        assertEquals(listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"), dualStack.tunnelRoutes)
        fixture.runtime.close()
    }

    @Test
    fun `failed startup engine cleanup remains owned until stop retries it`() {
        assumeLinuxX64()
        val events = mutableListOf<String>()
        val publicationFailure = IllegalStateException("publication failed")
        val cleanupFailure = IllegalStateException("engine cleanup failed")
        var closeAttempts = 0
        val fixture = fixture(
            events,
            afterConnect = { throw publicationFailure },
            closeEngine = {
                closeAttempts++
                if (closeAttempts == 1) throw cleanupFailure
            },
        )

        val thrown = assertThrows(IllegalStateException::class.java) { fixture.runtime.connect("fptn", "{}") }
        assertSame(publicationFailure, thrown)
        assertEquals(listOf(cleanupFailure), thrown.suppressed.toList())
        assertEquals("fptn", fixture.runtime.selectedEngineId)
        assertFalse(fixture.runtime.startupCleanupComplete)
        assertEquals(DesktopVpnController.State.STOPPED, fixture.runtime.stop())
        assertEquals(2, closeAttempts)
        assertNull(fixture.runtime.selectedEngineId)
        assertTrue(fixture.runtime.startupCleanupComplete)
        fixture.runtime.close()
    }

    private fun fixture(
        events: MutableList<String>,
        closeableEngine: Boolean = true,
        afterConnect: () -> Unit = {},
        capturePlan: (RoutePlan) -> Unit = {},
        closeEngine: () -> Unit = { events += "engine-close" },
    ): Fixture {
        val engine = object : DesktopProxyEngine, AutoCloseable {
            override val id = "fptn"
            override fun start(configJson: String): ProxyEngineSession {
                events += "engine-start"
                return ProxyEngineSession("127.0.0.1", 10_801) { events += "proxy-close" }
            }
            override fun close() = closeEngine()
        }
        val controller = DesktopVpnController(
            routeConfigurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    capturePlan(plan)
                    events += "route-activate"
                    return AutoCloseable { events += "route-close" }
                }
            },
            runtimeIdentityProvider = ::linuxRuntimeIdentity,
        )
        val runtime = LinuxDesktopVpnRuntime(
            controller = controller,
            privilegedProvider = HevPrivilegedProvider {
                events += "hev-start"
                object : HevProcessHandle {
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
            },
            engineFactory = { if (closeableEngine) engine else object : DesktopProxyEngine by engine {} },
            afterControllerConnect = afterConnect,
        )
        return Fixture(runtime)
    }

    private fun assumeLinuxX64() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(System.getProperty("os.arch") in setOf("amd64", "x86_64"))
    }

    private fun linuxRuntimeIdentity() = HevRuntimeIdentity(
        version = "2.20.0-ozero.1",
        platform = HevRuntimePlatform.LINUX_X86_64,
        executableSha256 = "0".repeat(64),
        wintunDllSha256 = null,
    )

    private data class Fixture(val runtime: LinuxDesktopVpnRuntime)
}
