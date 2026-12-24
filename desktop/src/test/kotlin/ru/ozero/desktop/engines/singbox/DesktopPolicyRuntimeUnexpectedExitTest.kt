package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopPolicyRuntimeUnexpectedExitTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `unexpected process exit invalidates verification while retaining leases until disconnect`() {
        val events = mutableListOf<String>()
        val processExit = CompletableFuture<Int>()
        val process = object : PolicyTunProcess {
            private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped
            override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State =
                PolicyTunProcess.State.Running(77).also { current = it }
            override fun state() = current
            override fun exitSignal() = processExit
            override fun stop(): PolicyTunProcess.State {
                events += "process:stop"
                return PolicyTunProcess.State.Stopped.also { current = it }
            }
        }
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = process,
                    deviceFactory = PolicyTunDeviceLeaseFactory { AutoCloseable { events += "device:close" } },
                    routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                        AutoCloseable { events += "routes:close" }
                    },
                    privateDataDirectory = directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                )
            },
        )
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val secondary = DesktopPolicyRuntimeTestTarget("gfvpn", 24002, events)
        runtime.use {
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                it.startTargets(listOf(target, secondary), false).get(5, TimeUnit.SECONDS),
            )
            val session = checkNotNull(it.currentPolicySession)
            assertTrue(it.markVerified(session))
            processExit.complete(23)

            val failed = it.snapshot()
            assertEquals(DesktopVpnController.State.FAILED, failed.state)
            assertEquals(
                "sing-box неожиданно завершил работу. Защищённые маршруты сохраняются до отключения.",
                failed.errorMessage,
            )
            assertTrue(failed.liveEngineIds.isEmpty())
            assertEquals(listOf("masque", "gfvpn"), failed.reservedEngineIds)
            assertFalse(it.markVerified(session))
            assertFalse(events.contains("routes:close"))
            assertEquals(0, target.closeCount.get())
            assertEquals(0, secondary.closeCount.get())

            assertTrue(it.disconnectSession(session).get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, it.snapshot().state)
            assertNull(it.currentPolicySession)
            assertEquals(1, target.closeCount.get())
            assertEquals(1, secondary.closeCount.get())
            assertTrue(it.snapshot().reservedEngineIds.isEmpty())
            assertEquals(
                listOf("process:stop", "routes:close", "device:close", "target:gfvpn", "target:masque"),
                events,
            )
        }
    }
}
