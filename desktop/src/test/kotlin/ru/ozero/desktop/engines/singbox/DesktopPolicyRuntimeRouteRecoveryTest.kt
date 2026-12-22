package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopPolicyRuntimeRouteRecoveryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `only the owner can retry failed route cleanup before a replacement starts`() {
        val events = mutableListOf<String>()
        val failure = IOException("private route failure")
        var routeAttempts = 0
        val runtime = DesktopPolicyRuntime(
            policyStore = DesktopRoutingPolicyStore(directory.resolve("policy.json")),
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = DesktopPolicyRuntimeFakeProcess(events),
                    deviceFactory = PolicyTunDeviceLeaseFactory {
                        AutoCloseable { events += "device:close" }
                    },
                    routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                        AutoCloseable {
                            events += "routes:close"
                            if (++routeAttempts == 1) throw failure
                        }
                    },
                    privateDataDirectory = directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                    runtimeOwner = AutoCloseable { events += "runtime:close" },
                )
            },
        )
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val replacement = DesktopPolicyRuntimeTestTarget("opera", 24002, events)
        runtime.use {
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                it.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS),
            )
            val session = checkNotNull(it.currentPolicySession)
            val probe = Job()
            assertTrue(it.attachProbe(session, probe))
            assertNull(it.disconnectIfOwnedBy("opera"))
            assertFalse(probe.isCancelled)

            assertFalse(checkNotNull(it.disconnectIfOwnedBy("masque")).get(5, TimeUnit.SECONDS))
            assertTrue(probe.isCancelled)
            assertSame(failure, it.snapshot().diagnosticFailure)
            assertEquals(DesktopVpnController.State.FAILED, it.snapshot().state)
            assertEquals(listOf("process:start", "process:stop", "routes:close"), events)
            assertNull(it.disconnectIfOwnedBy("opera"))
            assertEquals(
                DesktopProxyConnection.StartOutcome.Rejected,
                it.startTargets(listOf(replacement), false).get(5, TimeUnit.SECONDS),
            )

            assertTrue(checkNotNull(it.disconnectIfOwnedBy("masque")).get(5, TimeUnit.SECONDS))
            assertEquals(
                listOf("process:start", "process:stop", "routes:close", "process:stop", "routes:close") +
                    listOf("device:close", "target:masque", "runtime:close"),
                events,
            )
            assertNull(it.disconnectIfOwnedBy("masque"))
            assertEquals(0, replacement.closeCount.get())
        }
    }
}
