package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.LAN_BYPASS_CONFLICT
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopPolicyRuntimeFactoryFailureTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `runner factory failure retains only targets whose cleanup failed`() {
        val events = mutableListOf<String>()
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events, failFirstClose = true)
        val failure = IOException("Runner unavailable")
        var failRunner = true
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            runnerFactory = {
                if (failRunner) throw failure
                desktopPolicyRuntimeFakeRunner(directory, events)
            },
        )

        runtime.use {
            val result = it.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
            assertTrue(result is DesktopProxyConnection.StartOutcome.Failed)
            result as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(result.cleanupComplete)
            assertSame(failure, result.failure)
            assertEquals(1, failure.suppressed.size)
            assertEquals(1, target.closeCount.get())
            assertNull(it.currentPolicySession)
            assertEquals(DesktopVpnController.State.FAILED, it.snapshot().state)
            assertEquals("masque", it.snapshot().engineId)
            assertFalse("routes:activate" in events)

            val replacement = DesktopPolicyRuntimeTestTarget("opera", 24002, events)
            assertEquals(
                DesktopProxyConnection.StartOutcome.Rejected,
                it.startTargets(listOf(replacement), false).get(5, TimeUnit.SECONDS),
            )
            assertEquals(0, replacement.closeCount.get())
            assertTrue(it.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(2, target.closeCount.get())
            assertEquals(DesktopVpnController.State.STOPPED, it.snapshot().state)

            failRunner = false
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                it.startTargets(listOf(replacement), false).get(5, TimeUnit.SECONDS),
            )
            assertTrue(it.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(1, replacement.closeCount.get())
            assertEquals(2, target.closeCount.get())
        }
    }

    @Test
    fun `failed proxy start retains its engine owner until explicit stop succeeds`() {
        val engine = StartupProxy().apply {
            startFailure = IOException("start failed")
            failOwner = true
        }
        runtime().use { runtime ->
            val result = runtime.connectWithOutcome(engine, "{}", listOf("192.0.2.1"), false, "opera")
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(result.cleanupComplete)
            assertSame(engine.startFailure, result.failure)
            assertEquals(listOf("start", "owner", "owner"), engine.events)
            assertRetained(runtime, "opera")
            assertFalse(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertRetained(runtime, "opera")
            engine.failOwner = false
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(4, engine.events.count { it == "owner" })
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
        }
    }

    @Test
    fun `transient cleanup failure is retried before reporting a clean failed start`() {
        val engine = StartupProxy().apply {
            startFailure = IOException("startup failed")
            failFirstOwner = true
        }
        runtime().use { runtime ->
            val result = runtime.connectWithOutcome(engine, "{}", listOf("192.0.2.1"), false, "opera")
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(result.cleanupComplete)
            assertSame(engine.startFailure, result.failure)
            assertEquals(listOf("start", "owner", "owner"), engine.events)
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertTrue(runtime.snapshot().reservedEngineIds.isEmpty())
        }
    }

    @Test
    fun `post-start validation retains only the failing session without closing its successful owner twice`() {
        val engine = StartupProxy().apply {
            host = "192.0.2.88"
            failSession = true
        }
        runtime().use { runtime ->
            val result = runtime.connectWithOutcome(engine, "{}", listOf("192.0.2.1"), false, "opera")
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(result.cleanupComplete)
            assertEquals(listOf("start", "session", "owner", "session"), engine.events)
            assertRetained(runtime, "opera")
            engine.failSession = false
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(listOf("start", "session", "owner", "session", "session"), engine.events)
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
        }
    }

    @Test
    fun `a preallocated primary rejected by validation is still owned until cleanup succeeds`() {
        val engine = StartupProxy().apply { failOwner = true }
        runtime().use { runtime ->
            val result = runtime.connectWithOutcome(
                engine,
                """{"serverAddress":"node.example,192.0.2.1:443"}""",
                emptyList(),
                false,
                "opera",
            )
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(result.cleanupComplete)
            assertTrue(result.failure is IllegalArgumentException)
            assertEquals(listOf("owner", "owner"), engine.events)
            assertRetained(runtime, "opera")
            engine.failOwner = false
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(listOf("owner", "owner", "owner"), engine.events)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `marked primary allocated before an earlier factory fails must also be retained`() {
        val engine = StartupProxy("byedpi").apply { failOwner = true }
        val startupFailure = IOException("native target failed")
        runtime().use { runtime ->
            val result = runtime.connectWithOutcome(
                engine, "{}", emptyList(), false, "byedpi",
                additionalTargetFactories = listOf(PolicyTunTargetFactory("warp") { throw startupFailure }),
            ).get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertSame(startupFailure, result.failure)
            assertFalse(result.cleanupComplete)
            assertEquals(listOf("owner"), engine.events)
            assertRetained(runtime, "byedpi")
            engine.failOwner = false
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(listOf("owner", "owner"), engine.events)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    @EnabledOnOs(OS.LINUX)
    fun `cancelling a prior native start disposes the unstarted marked primary`(cleanupFails: Boolean) {
        val engine = StartupProxy("byedpi").apply { failOwner = cleanupFails }
        val entered = CountDownLatch(1)
        val hold = CountDownLatch(1)
        runtime().use { runtime ->
            val future = runtime.connectWithOutcome(
                engine, "{}", emptyList(), false, "byedpi",
                additionalTargetFactories = listOf(
                    PolicyTunTargetFactory("warp") {
                        entered.countDown()
                        hold.await()
                        error("Native target should have been interrupted")
                    },
                ),
            )
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertTrue(runtime.cancelConnect())
                val outcome = future.get(5, TimeUnit.SECONDS)
                assertEquals(listOf("owner"), engine.events)
                if (cleanupFails) {
                    assertTrue(outcome is DesktopProxyConnection.StartOutcome.Failed)
                    assertFalse((outcome as DesktopProxyConnection.StartOutcome.Failed).cleanupComplete)
                    assertRetained(runtime, "byedpi")
                    engine.failOwner = false
                    assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
                    assertEquals(listOf("owner", "owner"), engine.events)
                } else {
                    assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, outcome)
                    assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
                }
            } finally {
                hold.countDown()
                engine.failOwner = false
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `contradictory LAN bypass rejects before starting any target and disposes preallocated owner`() {
        val store = desktopPolicyTestStore(directory.resolve("lan-policy.json")).apply {
            saveConfig(RoutingConfig(privateDirect = false))
        }
        val owner = StartupProxy("opera")
        var runnerCreated = false
        DesktopPolicyRuntime(
            policyStore = store,
            runnerFactory = {
                runnerCreated = true
                error("No route runner for contradictory policy")
            },
        ).use { runtime ->
            val result = runtime.connectWithOutcome(
                owner, "{}", emptyList(), true, "opera",
                additionalTargetFactories = listOf(PolicyTunTargetFactory("warp") { error("No target startup") }),
            ).get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(result.cleanupComplete)
            assertEquals(LAN_BYPASS_CONFLICT, result.failure?.message)
            assertEquals(listOf("owner"), owner.events)
            assertFalse(runnerCreated)
            assertTrue(runtime.snapshot().reservedEngineIds.isEmpty())
        }
    }

    @Test
    fun `routing saved during native target preparation never installs the old rules`() {
        val store = desktopPolicyTestStore(directory.resolve("changed-policy.json")).apply {
            saveConfig(RoutingConfig(privateDirect = true))
        }
        val events = mutableListOf<String>()
        val target = DesktopPolicyRuntimeTestTarget("masque", 24000, events)
        var runnerCreated = false
        DesktopPolicyRuntime(
            policyStore = store,
            runnerFactory = {
                runnerCreated = true
                error("No runner for superseded routing snapshot")
            },
        ).use { runtime ->
            val factory = PolicyTunTargetFactory("masque") {
                store.saveConfig(RoutingConfig(privateDirect = false))
                target
            }
            val result = runtime.startTargets(
                emptyList(), false, targetFactories = listOf(factory),
            ).get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertEquals("The routing policy changed during connection startup.", result.failure?.message)
            assertTrue(result.cleanupComplete)
            assertFalse(runnerCreated)
            assertEquals(1, target.closeCount.get())
        }
    }

    private fun runtime() = DesktopPolicyRuntime(
        policyStore = desktopPolicyTestStore(directory.resolve("proxy-policy.json")),
        cancelPendingStarts = {},
        runnerFactory = { error("No route runner before target admission") },
    )

    private fun assertRetained(runtime: DesktopPolicyRuntime, owner: String) {
        assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
        assertEquals(listOf(owner), runtime.snapshot().reservedEngineIds)
        val replacement = DesktopPolicyRuntimeTestTarget("masque", 24001, mutableListOf())
        assertEquals(
            DesktopProxyConnection.StartOutcome.Rejected,
            runtime.startTargets(listOf(replacement), false).get(5, TimeUnit.SECONDS),
        )
        assertEquals(0, replacement.closeCount.get())
        val unaccepted = StartupProxy()
        assertEquals(
            DesktopProxyConnection.StartOutcome.Rejected,
            runtime.connectWithOutcome(unaccepted, "{}", listOf("192.0.2.1"), false, "opera")
                .get(5, TimeUnit.SECONDS),
        )
        assertTrue(unaccepted.events.isEmpty())
        unaccepted.close()
    }

    private class StartupProxy(override val id: String = "OPERA") : DesktopProxyEngine, AutoCloseable {
        val events = mutableListOf<String>()
        var startFailure: Throwable? = null
        var host = "127.0.0.1"
        var failOwner = false
        var failFirstOwner = false
        var failSession = false

        override fun start(configJson: String): ProxyEngineSession {
            events += "start"
            startFailure?.let { throw it }
            return ProxyEngineSession(host, 24001) {
                events += "session"
                check(!failSession) { "Session cleanup still pending" }
            }
        }

        override fun close() {
            events += "owner"
            check(!failOwner && !(failFirstOwner && events.count { it == "owner" } == 1)) {
                "Engine cleanup still pending"
            }
        }
    }

    @Test
    fun `runner factory failure with successful cleanup permits a new start immediately`() {
        val events = mutableListOf<String>()
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val failure = IOException("Runner unavailable")
        var failRunner = true
        DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            runnerFactory = {
                if (failRunner) throw failure
                desktopPolicyRuntimeFakeRunner(directory, events)
            },
        ).use { runtime ->
            val result = runtime.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
                as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(result.cleanupComplete)
            assertSame(failure, result.failure)
            assertEquals(1, target.closeCount.get())
            assertNull(runtime.currentPolicySession)
            val stopped = runtime.snapshot()
            assertEquals(DesktopVpnController.State.STOPPED, stopped.state)
            assertNull(stopped.engineId)
            assertEquals("masque", stopped.diagnosticEngineId)
            assertSame(failure, stopped.diagnosticFailure)
            assertFalse("routes:activate" in events)

            failRunner = false
            val replacement = DesktopPolicyRuntimeTestTarget("opera", 24002, events)
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                runtime.startTargets(listOf(replacement), false).get(5, TimeUnit.SECONDS),
            )
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(1, replacement.closeCount.get())
            assertEquals(1, target.closeCount.get())
        }
    }
}
