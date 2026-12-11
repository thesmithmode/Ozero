package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

class DesktopPolicyRuntimeTargetPreparationTest {
    @Test
    fun `multiple live target IDs are reported and closed once in reverse ownership order`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-test-")
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = { fakeRunner(directory, events) },
        )
        val first = TestTarget("masque", 24001, events)
        val result = runtime.startTargets(
            targets = listOf(first),
            bypassLan = false,
            targetFactories = listOf(PolicyTunTargetFactory("opera") { TestTarget("opera", 24002, events) }),
            activeEngineId = "masque",
        ).get(5, TimeUnit.SECONDS)

        assertEquals(DesktopProxyConnection.StartOutcome.Started, result)
        assertEquals(listOf("masque", "opera"), runtime.snapshot().liveEngineIds)
        assertEquals(SocksEndpoint("127.0.0.1", 24001), runtime.snapshot().activeProxyEndpoint)
        assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
        assertNull(runtime.snapshot().activeProxyEndpoint)
        assertEquals(1, first.closeCount.get())
        assertEquals(1, events.count { it == "target:opera" })
        assertTrue(events.indexOf("process:stop") < events.indexOf("routes:close"))
        assertTrue(events.indexOf("routes:close") < events.indexOf("device:close"))
        assertTrue(events.indexOf("device:close") < events.indexOf("target:opera"))
        assertTrue(events.indexOf("target:opera") < events.indexOf("target:masque"))
        runtime.close()
        deleteTree(directory)
    }

    @Test
    fun `target factory failure before runner start closes only created targets`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-factory-test-")
        val events = mutableListOf<String>()
        val runnerCreations = AtomicInteger()
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = {
                runnerCreations.incrementAndGet()
                fakeRunner(directory, events)
            },
        )
        val existing = TestTarget("masque", 24001, events)
        val failedTarget = TestTarget("wrong-id", 24002, events)
        val outcome = runtime.startTargets(
            targets = listOf(existing),
            bypassLan = false,
            targetFactories = listOf(PolicyTunTargetFactory("opera") { failedTarget }),
            activeEngineId = "masque",
        ).get(5, TimeUnit.SECONDS)

        assertTrue(outcome is DesktopProxyConnection.StartOutcome.Failed)
        assertEquals(0, runnerCreations.get())
        assertEquals(1, existing.closeCount.get())
        assertEquals(1, failedTarget.closeCount.get())
        assertFalse(runtime.snapshot().liveEngineIds.isNotEmpty())
        runtime.close()
        deleteTree(directory)
    }

    @Test
    fun `duplicate and mismatched target factories fail before runner creation and close owned targets`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-target-identity-test-")
        val events = mutableListOf<String>()
        val runnerCreations = AtomicInteger()
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = {
                runnerCreations.incrementAndGet()
                fakeRunner(directory, events)
            },
        )
        val initial = TestTarget("masque", 24001, events)
        val unexpected = TestTarget("opera", 24002, events)

        try {
            val duplicate = runtime.startTargets(
                targets = listOf(initial),
                bypassLan = false,
                targetFactories = listOf(
                    PolicyTunTargetFactory("masque") {
                        error("Duplicate target factory must not be invoked")
                    }
                ),
            ).get(5, TimeUnit.SECONDS)
            assertTrue(duplicate is DesktopProxyConnection.StartOutcome.Failed)
            assertEquals(0, runnerCreations.get())
            assertEquals(1, initial.closeCount.get())

            val mismatched = runtime.startTargets(
                targets = listOf(initial),
                bypassLan = false,
                targetFactories = listOf(PolicyTunTargetFactory("tgwss") { unexpected }),
            ).get(5, TimeUnit.SECONDS)
            assertTrue(mismatched is DesktopProxyConnection.StartOutcome.Failed)
            assertEquals(0, runnerCreations.get())
            assertEquals(2, initial.closeCount.get())
            assertEquals(1, unexpected.closeCount.get())
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
        } finally {
            runtime.close()
            deleteTree(directory)
        }
    }

    @Test
    fun `failed target preparation preserves its diagnostic cause and clears pending state`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-diagnostics-test-")
        val runtime = DesktopPolicyRuntime(DesktopRoutingPolicyStore(directory.resolve("routing.json")))
        val startFailure = IllegalStateException("startup token=private-value")

        try {
            val result = runtime.startTargets(
                targets = emptyList(),
                bypassLan = false,
                targetFactories = listOf(PolicyTunTargetFactory("smoke") { throw startFailure }),
                activeEngineId = "smoke",
            ).get(5, TimeUnit.SECONDS)

            val failed = result as? DesktopProxyConnection.StartOutcome.Failed
            assertTrue(failed != null)
            assertEquals(startFailure, failed?.failure)
            assertFalse(runtime.snapshot().operationPending)
            assertEquals(startFailure, runtime.snapshot().diagnosticFailure)
            assertNull(runtime.snapshot().activeProxyEndpoint)
        } finally {
            runtime.close()
            deleteTree(directory)
        }
    }
    private fun fakeRunner(directory: Path, events: MutableList<String>) = SingboxPolicyTunRunner(
        process = FakeProcess(events),
        deviceFactory = PolicyTunDeviceLeaseFactory {
            events += "device:create"
            AutoCloseable { events += "device:close" }
        },
        routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
            events += "routes:activate"
            AutoCloseable { events += "routes:close" }
        },
        privateDataDirectory = directory,
        interfaceProbe = PolicyTunInterfaceProbe { true },
        pollIntervalMillis = 1,
    )

    private class FakeProcess(private val events: MutableList<String>) : PolicyTunProcess {
        @Volatile private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
            events += "process:start"
            return PolicyTunProcess.State.Running(77).also { current = it }
        }

        override fun state(): PolicyTunProcess.State = current
        override fun exitSignal(): CompletableFuture<Int>? = null

        override fun stop(): PolicyTunProcess.State {
            events += "process:stop"
            current = PolicyTunProcess.State.Stopped
            return current
        }
    }

    private class TestTarget(
        override val engineId: String,
        override val port: Int,
        private val events: MutableList<String>,
    ) : PolicyTunTarget {
        val closeCount = AtomicInteger()
        override val upstreamHosts: List<String> = listOf("${engineId.lowercase()}.example")
        override val isBridge: Boolean = false
        override val interfaceName: String? = null
        override val host: String = "127.0.0.1"
        override val parentHelperLeaseId: String? = null
        override val startsAfterProtectedRoutes: Boolean = false
        override fun startAfterProtectedRoutes(bypassRoutes: Collection<String>) = Unit
        override fun exitSignal(): CompletionStage<*>? = null
        override fun isExited(): Boolean = false
        override fun outboundJson(): JSONObject = JSONObject()
            .put("type", "socks")
            .put("tag", "engine")
            .put("server", host)
            .put("server_port", port)

        override fun close() {
            closeCount.incrementAndGet()
            events += "target:$engineId"
        }
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { entries ->
            entries.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}
