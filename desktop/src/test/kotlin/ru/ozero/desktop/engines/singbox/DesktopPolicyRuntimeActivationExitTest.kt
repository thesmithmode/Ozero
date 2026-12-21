package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopPolicyRuntimeActivationExitTest {
    @TempDir
    lateinit var directory: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an exit during route activation retains protection until explicit cleanup`(targetExits: Boolean) {
        val events = mutableListOf<String>()
        val exited = AtomicBoolean(false)
        val targetLease = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val target = object : PolicyTunTarget by targetLease {
            override fun isExited() = targetExits && exited.get()
        }
        val process = object : PolicyTunProcess {
            override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State =
                PolicyTunProcess.State.Running(77)

            override fun state(): PolicyTunProcess.State =
                if (!targetExits && exited.get()) PolicyTunProcess.State.Stopped else PolicyTunProcess.State.Running(77)

            override fun exitSignal(): CompletableFuture<Int>? = null

            override fun stop(): PolicyTunProcess.State {
                events += "process:stop"
                return PolicyTunProcess.State.Stopped
            }
        }
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("policy.json")),
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = process,
                    deviceFactory = PolicyTunDeviceLeaseFactory { AutoCloseable { events += "device:close" } },
                    routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                        exited.set(true)
                        AutoCloseable { events += "routes:close" }
                    },
                    privateDataDirectory = directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                )
            },
        )
        runtime.use {
            val result = it.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
            assertTrue(result is DesktopProxyConnection.StartOutcome.Failed)
            result as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(result.cleanupComplete)
            assertNull(result.failure)
            assertEquals(DesktopVpnController.State.FAILED, it.snapshot().state)
            assertNull(it.currentPolicySession)
            assertTrue(events.isEmpty())
            assertEquals(0, targetLease.closeCount.get())

            assertTrue(it.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, it.snapshot().state)
            assertEquals(listOf("process:stop", "routes:close", "device:close", "target:masque"), events)
        }
    }
}
