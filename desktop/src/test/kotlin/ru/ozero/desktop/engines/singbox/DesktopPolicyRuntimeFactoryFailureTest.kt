package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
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
