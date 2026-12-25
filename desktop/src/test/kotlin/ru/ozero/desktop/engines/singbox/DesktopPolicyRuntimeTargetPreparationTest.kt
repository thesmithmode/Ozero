package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import ru.ozero.desktop.LinuxTelegramWssPolicyTarget
import ru.ozero.desktop.orderLinuxTelegramPolicyFactories
import ru.ozero.desktop.engines.warp.DesktopWarpEgressTarget
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingPresets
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
    @EnabledOnOs(OS.LINUX)
    fun `grouped Telegram owns WARP once after other native admission and becomes the active route`(
        @TempDir directory: Path,
    ) {
        val events = mutableListOf<String>()
        val group = "09c7ef09-5515-4d22-91cf-5fce81df09b4"
        val warp = DesktopWarpEgressTarget(
            "ozero-warp-lab", 1280, listOf("10.4.0.2/32"), listOf("192.0.2.10"),
            "11111111-1111-4111-8111-111111111111", ready = true, peerHandshakeConfirmed = true,
        )
        val exit = CompletableFuture<Throwable>()
        val fptn = DesktopPolicyTunBridgeTarget(
            "fptn", "ozero-fptn", listOf("192.0.2.20"), "22222222-2222-4222-8222-222222222222", false, group,
        )
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
        )
        runtime.use {
            val native = PolicyTunTargetFactory("fptn") {
                events += "prepare:fptn"
                PolicyTunTargetBridge(fptn, AutoCloseable { events += "close:fptn" }, { false }, null)
            }
            val primary = PolicyTunTargetFactory("tgwss") {
                events += "prepare:tgwss-warp"
                LinuxTelegramWssPolicyTarget(
                    24000, warp, false, AutoCloseable { events += "close:tgwss-warp" }, { true }, exit, group,
                )
            }
            val alias = PolicyTunTargetFactory("warp") {
                events += "alias:warp"
                PolicyTunTargetBridge.fromWarp("warp", warp, AutoCloseable {}, { true }, exit, group)
            }
            assertEquals(listOf(primary, native), orderLinuxTelegramPolicyFactories(primary, null, listOf(native)))
            val outcome = runtime.startTargets(
                emptyList(), false, orderLinuxTelegramPolicyFactories(primary, alias, listOf(native)),
                activeEngineId = "tgwss",
            ).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, outcome)
            assertEquals(listOf("prepare:fptn", "prepare:tgwss-warp", "alias:warp"), events.take(3))
            assertEquals(listOf("tgwss", "fptn", "warp"), runtime.snapshot().liveEngineIds)
            assertEquals(SocksEndpoint("127.0.0.1", 24000), runtime.snapshot().activeProxyEndpoint)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(1, events.count { it == "close:tgwss-warp" })
            assertTrue(events.indexOf("device:close") < events.indexOf("close:tgwss-warp"))
            assertTrue(events.indexOf("close:fptn") < events.indexOf("close:tgwss-warp"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["warp", "fptn", "urnetwork", "singbox", "byedpi-singbox"])
    @EnabledOnOs(OS.LINUX)
    fun `secondary Telegram retains one WARP owner but the selected engine remains primary`(
        active: String,
        @TempDir directory: Path,
    ) {
        val events = mutableListOf<String>()
        val warp = DesktopWarpEgressTarget(
            "ozero-warp-lab", 1280, listOf("10.4.0.2/32"), listOf("192.0.2.10"),
            "11111111-1111-4111-8111-111111111111", ready = true, peerHandshakeConfirmed = true,
        )
        val group = "09c7ef09-5515-4d22-91cf-5fce81df09b4".takeIf { active in setOf("warp", "fptn", "urnetwork") }
        val exit = CompletableFuture<Throwable>()
        val store = desktopPolicyTestStore(directory.resolve("routing.json"))
        store.saveConfig(RoutingPresets.fullTunnel().copy(finalAction = RoutingGroupAction.engine("tgwss")))
        val telegram = PolicyTunTargetFactory("tgwss") {
            events += "prepare:tgwss-warp"
            LinuxTelegramWssPolicyTarget(
                24000, warp, false, AutoCloseable { events += "close:tgwss-warp" }, { true }, exit, group,
            )
        }
        val alias = group?.let {
            PolicyTunTargetFactory("warp") {
                events += "alias:warp"
                PolicyTunTargetBridge.fromWarp("warp", warp, AutoCloseable {}, { true }, exit, group)
            }
        }
        val additional = if (active == "warp") {
            emptyList()
        } else {
            listOf(
                PolicyTunTargetFactory(active) {
                    events += "prepare:$active"
                    if (group != null) {
                        PolicyTunTargetBridge(
                            DesktopPolicyTunBridgeTarget(
                                active, "ozero-$active", listOf("192.0.2.20"),
                                "22222222-2222-4222-8222-222222222222", false, group,
                            ),
                            AutoCloseable { events += "close:$active" }, { false }, null,
                        )
                    } else {
                        DesktopPolicyRuntimeTestTarget(active, 24001, events)
                    }
                },
            )
        }
        DesktopPolicyRuntime(store, runnerFactory = {
            desktopPolicyRuntimeFakeRunner(directory, events)
        }).use { runtime ->
            val factories = orderLinuxTelegramPolicyFactories(telegram, alias, additional)
            val result = runtime.startTargets(
                emptyList(), false, factories, activeEngineId = active,
            ).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, result)
            assertEquals(active, runtime.snapshot().engineId)
            assertEquals(active, runtime.snapshot().liveEngineIds.first())
            assertEquals(1, runtime.snapshot().liveEngineIds.count { it == "tgwss" })
            if (group != null) {
                assertEquals(1, runtime.snapshot().liveEngineIds.count { it == "warp" })
                assertTrue(events.indexOf("prepare:tgwss-warp") < events.indexOf("alias:warp"))
                if (active !=
                    "warp"
                ) {
                    assertTrue(events.indexOf("prepare:$active") < events.indexOf("prepare:tgwss-warp"))
                }
            } else {
                assertFalse("warp" in runtime.snapshot().liveEngineIds)
                assertEquals(SocksEndpoint("127.0.0.1", 24001), runtime.snapshot().activeProxyEndpoint)
                assertTrue(events.indexOf("prepare:tgwss-warp") < events.indexOf("prepare:$active"))
            }
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(1, events.count { it == "close:tgwss-warp" })
            assertTrue(events.indexOf("device:close") < events.indexOf("close:tgwss-warp"))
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
