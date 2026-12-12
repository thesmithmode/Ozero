package ru.ozero.desktop.vpn.linux

import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class LinuxDesktopRouteOwnershipRecoveryTest {
    @Test
    fun `a failed route removal blocks replacement until releases complete in ownership order`() {
        val session = Session()
        session.runtime.use { runtime ->
            runtime.connect("fptn", "{}", bypassLan = true, ipv6Enabled = false)
            assertTrue(runtime.markVerified())
            val plan = session.plans.single()
            assertTrue(plan.bypassLan)
            assertFalse(plan.tunnelRoutes.any { ':' in it })
            assertEquals(plan.interfaceName, runtime.tunnelInterfaceName)
            assertNull(runtime.engineState)
            session.failRouteCleanup = true
            assertThrows(IllegalStateException::class.java) { runtime.connect("fptn", "{}") }
            assertEquals(State.FAILED, runtime.state)
            assertSame(session.routeFailure, runtime.failure)
            assertFalse(runtime.startupCleanupComplete)
            assertEquals(1, session.plans.size)
            assertEquals(0, session.engineStops)
            assertThrows(IllegalStateException::class.java) { runtime.close() }
            assertEquals(0, session.engineStops)
            session.failRouteCleanup = false
            assertEquals(State.ACTIVE_UNVERIFIED, runtime.connect("fptn", "{}"))
            assertTrue(session.plans.last().tunnelRoutes.any { ':' in it })
            assertEquals(1, session.engineStops)
            assertEquals(2, session.plans.size)
            assertEquals(State.STOPPED, runtime.stop())
            assertEquals(2, session.engineStops)
            assertEquals(2, session.tunnelStops)
            assertTrue(runtime.startupCleanupComplete)
        }
    }

    @Test
    fun `failed startup after activation retains the route and owner for stop retry`() {
        val session = Session()
        session.runtime.use { runtime ->
            val startFailure = IllegalStateException("activation verification failed")
            runtime.afterControllerConnect = {
                session.failRouteCleanup = true
                throw startFailure
            }
            assertSame(startFailure, assertThrows(IllegalStateException::class.java) { runtime.connect("fptn", "{}") })
            assertEquals(State.FAILED, runtime.state)
            assertSame(startFailure, runtime.failure)
            assertEquals("fptn", runtime.selectedEngineId)
            assertEquals(0, session.engineStops)
            assertFalse(runtime.startupCleanupComplete)
            session.failRouteCleanup = false
            assertEquals(State.STOPPED, runtime.stop())
            assertEquals(1, session.engineStops)
            assertNull(runtime.selectedEngineId)
            assertTrue(runtime.startupCleanupComplete)
        }
    }

    @Test
    fun `engine cleanup failures after activation preserve the original error without self suppression`() {
        for (sameFailure in listOf(false, true)) {
            val session = Session()
            session.runtime.use { runtime ->
                val first = IllegalStateException("startup verification")
                val cleanup = if (sameFailure) first else IllegalStateException("owner cleanup")
                session.engineFailure = cleanup
                runtime.afterControllerConnect = { throw first }
                assertSame(first, assertThrows(IllegalStateException::class.java) { runtime.connect("fptn", "{}") })
                assertEquals(if (sameFailure) emptyList() else listOf(cleanup), first.suppressed.toList())
                assertEquals(1, session.tunnelStops)
                assertFalse(runtime.startupCleanupComplete)
                session.engineFailure = null
                assertEquals(State.STOPPED, runtime.stop())
                assertEquals(2, session.engineStops)
                assertEquals(1, session.tunnelStops)
            }
        }
    }

    @Test
    fun `a late verification during replacement cannot hide subsequent provider loss`() {
        val session = Session()
        session.runtime.use { runtime ->
            runtime.connect("fptn", "{}")
            var accepted = false
            runtime.afterControllerConnect = { accepted = runtime.markVerified() }
            val published = runtime.connect("fptn", "{}")

            assertFalse(accepted)
            assertEquals(State.ACTIVE_UNVERIFIED, published)
            assertTrue(runtime.markVerified())
            val failure = IllegalStateException("provider lost")
            session.tunnelExit.completeExceptionally(failure)
            assertEquals(State.FAILED, runtime.state)
            assertSame(failure, runtime.failure)
            assertFalse(runtime.markVerified())
            assertEquals(State.STOPPED, runtime.stop())
            assertTrue(runtime.startupCleanupComplete)
        }
    }

    private class Session {
        init {
            assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
            assumeTrue(System.getProperty("os.arch") in setOf("amd64", "x86_64"))
        }

        val plans = mutableListOf<RoutePlan>()
        var failRouteCleanup = false
        val routeFailure = IllegalStateException("route owner still busy")
        var engineFailure: Throwable? = null
        var engineStops = 0
        var tunnelStops = 0
        lateinit var tunnelExit: CompletableFuture<Int>
        val runtime = LinuxDesktopVpnRuntime(
            controller = DesktopVpnController(
                routeConfigurator = object : RouteConfigurator {
                    override fun activate(plan: RoutePlan): AutoCloseable {
                        plans += plan
                        return AutoCloseable { if (failRouteCleanup) throw routeFailure }
                    }
                },
                runtimeIdentityProvider = {
                    HevRuntimeIdentity("2.20.0-ozero.1", HevRuntimePlatform.LINUX_X86_64, "0".repeat(64), null)
                },
            ),
            privilegedProvider = HevPrivilegedProvider {
                object : HevProcessHandle {
                    override val onExit = CompletableFuture<Int>().also { tunnelExit = it }
                    override fun isAlive() = !onExit.isDone
                    override fun awaitExit(timeoutMillis: Long) = onExit.isDone
                    override fun exitCodeOrNull(): Int? = if (onExit.isDone) 0 else null
                    override fun close() {
                        tunnelStops++
                        onExit.complete(0)
                    }
                }
            },
            engineFactory = {
                object : DesktopProxyEngine, AutoCloseable {
                    override val id = "fptn"
                    override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 10801) {}
                    override fun close() {
                        engineStops++
                        engineFailure?.let { throw it }
                    }
                }
            },
        )
    }
}
