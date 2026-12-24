package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

class DesktopPolicyRuntimeTargetPreparationTest {
    @Test
    fun `preparation rollback blocks proxy startup until retained target closes`(@TempDir directory: Path) {
        val store = desktopPolicyTestStore(directory.resolve("policy.json"))
        var attempts = 0
        val target = object : PolicyTunTarget by DesktopPolicyRuntimeTestTarget("masque", 24001, mutableListOf()) {
            override fun close() {
                if (++attempts < 3) error("still busy")
            }
        }
        val replacement = object : DesktopProxyEngine {
            override val id = "singbox"
            override fun start(configJson: String): Nothing = error("Unexpected proxy startup")
        }
        DesktopPolicyRuntime(store) { error("Unexpected runner creation") }.use { runtime ->
            val outcome = runtime.startTargets(
                listOf(target),
                bypassLan = false,
                targetFactories = listOf(PolicyTunTargetFactory("opera") { error("unavailable") }),
            ).get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(outcome.cleanupComplete)
            assertFalse(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertTrue(runtime.snapshot().errorMessage.orEmpty().contains("журнале"))
            val attempt = runtime.connectWithOutcome(replacement, "{}", listOf("192.0.2.1"), false)
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, attempt.get(5, TimeUnit.SECONDS))
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(3, attempts)
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `marked chain is prepared after other targets but remains active`(@TempDir directory: Path) {
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
        )
        runtime.use {
            val result = runtime.startTargets(
                emptyList(), false,
                listOf("byedpi-singbox", "opera").mapIndexed { index, id ->
                    PolicyTunTargetFactory(id) {
                        events += "prepare:$id"
                        DesktopPolicyRuntimeTestTarget(id, 24001 + index, events)
                    }
                },
                activeEngineId = "byedpi-singbox",
            ).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, result)
            assertEquals(listOf("prepare:opera", "prepare:byedpi-singbox"), events.take(2))
            assertEquals(listOf("byedpi-singbox", "opera"), runtime.snapshot().liveEngineIds)
            assertEquals(SocksEndpoint("127.0.0.1", 24001), runtime.snapshot().activeProxyEndpoint)
        }
    }

    @Test
    fun `multiple live target IDs are reported and closed once in reverse ownership order`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-test-")
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
        )
        val first = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val result = runtime.startTargets(
            targets = listOf(first),
            bypassLan = false,
            targetFactories = listOf(
                PolicyTunTargetFactory("opera") {
                    DesktopPolicyRuntimeTestTarget("opera", 24002, events)
                },
            ),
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
        deleteDesktopPolicyRuntimeTree(directory)
    }

    @Test
    fun `target factory failure before runner start closes only created targets`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-factory-test-")
        val events = mutableListOf<String>()
        val runnerCreations = AtomicInteger()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = {
                runnerCreations.incrementAndGet()
                desktopPolicyRuntimeFakeRunner(directory, events)
            },
        )
        val existing = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val failedTarget = DesktopPolicyRuntimeTestTarget("wrong-id", 24002, events)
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
        deleteDesktopPolicyRuntimeTree(directory)
    }

    @Test
    fun `duplicate and mismatched target factories fail before runner creation and close owned targets`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-target-identity-test-")
        val events = mutableListOf<String>()
        val runnerCreations = AtomicInteger()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = {
                runnerCreations.incrementAndGet()
                desktopPolicyRuntimeFakeRunner(directory, events)
            },
        )
        val initial = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val unexpected = DesktopPolicyRuntimeTestTarget("opera", 24002, events)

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
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `failed target preparation preserves its diagnostic cause and clears pending state`() {
        val directory = Files.createTempDirectory("ozero-policy-runtime-diagnostics-test-")
        val runtime = DesktopPolicyRuntime(desktopPolicyTestStore(directory.resolve("routing.json")))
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
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }
}
