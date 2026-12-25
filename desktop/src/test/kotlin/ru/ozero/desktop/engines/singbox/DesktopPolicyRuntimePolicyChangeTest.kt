package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity
import ru.ozero.shared.routingui.RoutingConfig

class DesktopPolicyRuntimePolicyChangeTest {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `changed mixed target plan fails before native start and rolls back acquired owners`() {
        val directory = Files.createTempDirectory("ozero-policy-handover-")
        val events = mutableListOf<String>()
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json")),
            runnerFactory = { error("A rejected handover must not create a tunnel") },
        )
        val primary = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val factories = listOf(
            PolicyTunTargetFactory("warp", AutoCloseable { events += "close:warp" }) {
                error("A rejected handover must not start WARP")
            },
            PolicyTunTargetFactory("fptn", AutoCloseable { events += "close:fptn" }) {
                error("A rejected handover must not start FPTN")
            },
        )
        try {
            val result = runtime.startTargets(
                listOf(primary), false, factories, activeEngineId = "masque", consentHandover = true,
                handoverIdentity = LinuxRouteHandoverIdentity("tun0", 7, "network-manager"),
            ).get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(result.cleanupComplete)
            assertEquals(listOf("close:fptn", "close:warp", "target:masque"), events)
            assertFalse(runtime.snapshot().operationPending)
        } finally {
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `changed routing policy aborts startup and preserves failed cleanup for retry`(failCleanup: Boolean) {
        val directory = Files.createTempDirectory("ozero-policy-change-")
        val store = DesktopRoutingPolicyStore(directory.resolve("routing.json"))
        store.saveConfig(RoutingConfig(privateDirect = false))
        val events = mutableListOf<String>()
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val cleanupAttempts = AtomicInteger()
        val process = object : PolicyTunProcess {
            private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

            override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
                store.saveConfig(RoutingConfig(privateDirect = true))
                return PolicyTunProcess.State.Running(77).also { current = it }
            }

            override fun state(): PolicyTunProcess.State = current
            override fun exitSignal() = null
            override fun stop(): PolicyTunProcess.State = PolicyTunProcess.State.Stopped.also { current = it }
        }
        val runtime = DesktopPolicyRuntime(
            policyStore = store,
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = process,
                    deviceFactory = PolicyTunDeviceLeaseFactory { AutoCloseable {} },
                    routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                        AutoCloseable {
                            if (cleanupAttempts.incrementAndGet() == 1 && failCleanup) error("cleanup failed")
                        }
                    },
                    privateDataDirectory = directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                    pollIntervalMillis = 1,
                )
            },
        )
        try {
            val result = runtime.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
            val failed = result as DesktopProxyConnection.StartOutcome.Failed
            assertEquals(!failCleanup, failed.cleanupComplete)
            assertTrue(failed.failure is IllegalStateException)
            assertTrue(failed.failure?.message.orEmpty().contains("routing policy changed"))
            assertFalse(runtime.snapshot().state == DesktopVpnController.State.VERIFIED)
            assertTrue(runtime.currentPolicySession == null)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(1, target.closeCount.get())
            assertEquals(if (failCleanup) 2 else 1, cleanupAttempts.get())
        } finally {
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }

    @Test
    fun `mismatched active engine fails before the runner and closes prepared targets`() {
        val directory = Files.createTempDirectory("ozero-policy-active-engine-")
        val policyStore = DesktopRoutingPolicyStore(directory.resolve("routing.json"))
        policyStore.saveConfig(RoutingConfig())
        val events = mutableListOf<String>()
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val runtime = DesktopPolicyRuntime(
            policyStore = policyStore,
            runnerFactory = { error("Runner must not start for a mismatched active engine") },
        )
        try {
            val result = runtime.startTargets(listOf(target), false, activeEngineId = "opera")
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(result.cleanupComplete)
            assertTrue(result.failure is IllegalArgumentException)
            assertTrue(result.failure?.message.orEmpty().contains("active routing engine does not match"))
            assertEquals(1, target.closeCount.get())
            assertTrue(runtime.currentPolicySession == null)
        } finally {
            runtime.close()
            deleteDesktopPolicyRuntimeTree(directory)
        }
    }
}
