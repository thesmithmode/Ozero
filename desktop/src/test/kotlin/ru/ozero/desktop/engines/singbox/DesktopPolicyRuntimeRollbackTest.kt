package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.ProxyEngineSession

class DesktopPolicyRuntimeRollbackTest {
    @TempDir
    lateinit var directory: Path
    private val events = mutableListOf<String>()
    private val engine = object : DesktopProxyEngine {
        override val id = "singbox"
        override fun start(configJson: String): ProxyEngineSession {
            events += "engine:start"
            return ProxyEngineSession("127.0.0.1", 24001) { events += "engine:close" }
        }
    }

    private fun runtime(owner: AutoCloseable) = DesktopPolicyRuntime(
        policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
        runnerFactory = {
            SingboxPolicyTunRunner(
                process = DesktopPolicyRuntimeFakeProcess(events),
                deviceFactory = PolicyTunDeviceLeaseFactory { error("device rejected") },
                routeFactory = PolicyTunRouteLeaseFactory { _, _ -> error("Unexpected routing") },
                privateDataDirectory = directory,
                interfaceProbe = PolicyTunInterfaceProbe { true },
                runtimeOwner = owner,
            )
        },
    )

    private fun DesktopPolicyRuntime.start(useEngine: Boolean): DesktopProxyConnection.StartOutcome {
        val attempt = if (useEngine) {
            connectWithOutcome(engine, "{}", listOf("192.0.2.1"), false)
        } else {
            startTargets(listOf(DesktopPolicyRuntimeTestTarget("masque", 24001, events)), false)
        }
        return attempt.get(5, TimeUnit.SECONDS)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `runtime disposal failure retains ownership after startup has released the target`(useEngine: Boolean) {
        val removal = IOException("runtime busy")
        var attempts = 0
        val owner = AutoCloseable {
            if (++attempts < 4) throw removal
        }

        runtime(owner).use { runtime ->
            val start = runtime.start(useEngine) as DesktopProxyConnection.StartOutcome.Failed
            val primary = checkNotNull(start.failure)
            assertFalse(start.cleanupComplete)
            assertEquals("device rejected", primary.message)
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertNull(runtime.snapshot().activeProxyEndpoint)
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, runtime.start(useEngine))
            assertSame(removal, primary.suppressed.singleOrNull())
            repeat(2) {
                assertFalse(runtime.disconnect().get(5, TimeUnit.SECONDS))
                assertSame(primary, runtime.snapshot().diagnosticFailure)
                assertSame(removal, primary.suppressed.single())
            }

            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(4, attempts)
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertEquals(1, events.count { it == if (useEngine) "engine:close" else "target:masque" })
        }
    }

    @Test
    fun `successful rollback leaves no runtime or target after device rejection`() {
        runtime(AutoCloseable { events += "runtime:close" }).use { runtime ->
            repeat(2) {
                val failure = runtime.start(false) as DesktopProxyConnection.StartOutcome.Failed
                assertTrue(failure.cleanupComplete)
                assertEquals("device rejected", failure.failure?.message)
                assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
                assertNull(runtime.currentPolicySession)
                val diagnostic = runtime.snapshot().errorMessage
                assertNull(runtime.disconnectIfOwnedBy("masque"))
                assertEquals(diagnostic, runtime.snapshot().errorMessage)
                assertSame(failure.failure, runtime.snapshot().diagnosticFailure)
            }
        }
        assertEquals(2, events.count { it == "target:masque" })
        assertEquals(2, events.count { it == "runtime:close" })
    }

    @Test
    fun `cancel during proxy activation retains the runner if runtime disposal fails`() {
        val removal = IOException("runtime busy")
        var attempts = 0
        lateinit var runtime: DesktopPolicyRuntime
        runtime = DesktopPolicyRuntime(desktopPolicyTestStore(directory.resolve("policy.json"))) {
            SingboxPolicyTunRunner(
                process = DesktopPolicyRuntimeFakeProcess(events),
                deviceFactory = PolicyTunDeviceLeaseFactory { AutoCloseable { events += "device:close" } },
                routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                    check(runtime.cancelConnect())
                    AutoCloseable { events += "routes:close" }
                },
                privateDataDirectory = directory,
                interfaceProbe = PolicyTunInterfaceProbe { true },
                runtimeOwner = AutoCloseable { if (++attempts == 1) throw removal },
            )
        }
        runtime.use {
            val result = it.start(true) as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(result.cleanupComplete)
            assertTrue(result.failure is java.util.concurrent.CancellationException)
            assertSame(removal, checkNotNull(result.failure).suppressed.single())
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, it.start(true))
            assertTrue(it.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(2, attempts)
            assertEquals(1, events.count { event -> event == "engine:close" })
            assertEquals(1, events.count { event -> event == "routes:close" })
        }
    }

    @Test
    fun `failure before handoff retains the runtime and preserves both diagnostics`() {
        val cleanup = IOException("runtime removal failed")
        var attempts = 0
        val owner = AutoCloseable { if (++attempts == 1) throw cleanup }
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        runtime(owner).use { runtime ->
            val result = runtime.startTargets(listOf(target), false, dnsServerAddress = "invalid")
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed

            assertFalse(result.cleanupComplete)
            assertTrue(result.failure is IllegalArgumentException)
            assertSame(cleanup, checkNotNull(result.failure).suppressed.single())
            assertEquals(1, target.closeCount.get())
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(2, attempts)
            assertEquals(1, target.closeCount.get())
        }
    }

    @Test
    fun `failed proxy release blocks replacement and preserves the original device failure`() {
        var releases = 0
        val proxy = object : DesktopProxyEngine {
            override val id = "singbox"
            override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 24002) {
                if (++releases == 1) error("busy")
            }
        }
        runtime(AutoCloseable { events += "runtime:close" }).use { runtime ->
            val failed = runtime.connectWithOutcome(proxy, "{}", listOf("192.0.2.2"), false)
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            val failure = checkNotNull(failed.failure)
            assertEquals("device rejected", failure.message)
            assertEquals("busy", failure.suppressed.single().cause?.message)
            assertFalse(failed.cleanupComplete)
            assertNull(runtime.currentPolicySession)
            assertFalse(runtime.markVerified())
            assertTrue(events.none { it == "runtime:close" })
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(2, releases)
            assertEquals(1, events.count { it == "runtime:close" })
        }
    }

    @Test
    fun `cancellation in one factory prevents acquiring another target`() {
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        runtime(AutoCloseable {}).use { runtime ->
            val factories = listOf(
                PolicyTunTargetFactory("masque") {
                    check(runtime.cancelConnect())
                    target
                },
                PolicyTunTargetFactory("opera") {
                    events += "opera:start"
                    DesktopPolicyRuntimeTestTarget("opera", 24002, events)
                },
            )
            val result = runtime.startTargets(emptyList(), false, factories).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, result)
            assertEquals(listOf("target:masque"), events)
        }
    }

    @Test
    fun `target rollback keeps distinct failures in release order and retries only failed closures`() {
        val primary = IOException("preparation failed")
        val first = IOException("first")
        val second = IOException("second")
        fun target(id: String, failure: Throwable): PolicyTunTarget {
            val delegate = DesktopPolicyRuntimeTestTarget(id, 24001, events)
            return object : PolicyTunTarget by delegate {
                override fun close() {
                    delegate.close()
                    if (delegate.closeCount.get() == 1) throw failure
                }
            }
        }
        runtime(AutoCloseable {}).use { runtime ->
            val targets = listOf(target("masque", first), target("opera", second), target("singbox", primary))
            val factories = listOf(PolicyTunTargetFactory("extra") { throw primary })
            val failed = runtime.startTargets(targets, false, factories)
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(failed.cleanupComplete)
            assertSame(primary, failed.failure)
            assertEquals(listOf(second, first), primary.suppressed.toList())
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(List(2) { listOf("target:singbox", "target:opera", "target:masque") }.flatten(), events)
        }
    }

    @Test
    fun `unexpected disposal error before handoff remains retryable with the original diagnostic`() {
        val cleanup = AssertionError("private runtime error")
        var attempts = 0
        val owner = AutoCloseable { if (++attempts == 1) throw cleanup }
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        runtime(owner).use { runtime ->
            val result = runtime.startTargets(listOf(target), false, dnsServerAddress = "invalid")
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(result.cleanupComplete)
            assertTrue(result.failure is IllegalArgumentException)
            assertSame(cleanup, checkNotNull(result.failure).suppressed.single())
            assertFalse(result.message.contains("private"))
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(2, attempts)
        }
    }

    @Test
    fun `unexpected owner error during disconnect leaves a retryable sanitized failure`() {
        var releases = 0
        val failure = AssertionError("token=private-value")
        val owner = AutoCloseable { if (++releases == 1) throw failure }
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events, owner) },
        )
        runtime.use {
            assertEquals(DesktopProxyConnection.StartOutcome.Started, runtime.start(false))
            assertTrue(runtime.markVerified(checkNotNull(runtime.currentPolicySession)))
            assertFalse(runtime.stopAndClose())
            assertSame(failure, runtime.snapshot().diagnosticFailure)
            assertFalse(runtime.snapshot().errorMessage.orEmpty().contains("private-value"))
            assertFalse(runtime.snapshot().operationPending)
            assertTrue(runtime.stopAndClose())
            assertEquals(2, releases)
            assertEquals(1, events.count { it == "target:masque" })
        }
    }

    @Test
    fun `shutdown still waits for cleanup when the disconnect observer cancels`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closingEntered = CountDownLatch(1)
        val owner = AutoCloseable {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events, owner) },
        )
        try {
            assertEquals(DesktopProxyConnection.StartOutcome.Started, runtime.start(false))
            val observer = runtime.disconnect()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(observer.cancel(false))
            val closing = CompletableFuture.supplyAsync {
                closingEntered.countDown()
                runtime.stopAndClose()
            }
            assertTrue(closingEntered.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { closing.get(100, TimeUnit.MILLISECONDS) }
            release.countDown()
            assertTrue(closing.get(5, TimeUnit.SECONDS))
            assertTrue(observer.isCancelled)
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, runtime.start(false))
        } finally {
            release.countDown()
            runtime.close()
        }
    }

    @Test
    fun `concurrent close waits for route cleanup and rejects new starts`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owner = AutoCloseable {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events, owner) },
        )
        try {
            assertEquals(DesktopProxyConnection.StartOutcome.Started, runtime.start(false))
            val first = CompletableFuture.supplyAsync { runtime.stopAndClose() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = CompletableFuture.supplyAsync { runtime.stopAndClose() }
            assertThrows(TimeoutException::class.java) { second.get(100, TimeUnit.MILLISECONDS) }
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, runtime.start(false))
            release.countDown()
            assertTrue(first.get(5, TimeUnit.SECONDS))
            assertTrue(second.get(5, TimeUnit.SECONDS))
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, runtime.start(false))
        } finally {
            release.countDown()
            runtime.close()
        }
    }
}
