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

class DesktopPolicyRuntimeRetainedTargetsTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `failed target cleanup retains only unreleased targets across close attempts`() {
        val events = mutableListOf<String>()
        val first = RetainedTarget("masque", 24001, events, failures = 1)
        val second = RetainedTarget("opera", 24002, events, failures = 2)
        val startupFailure = IOException("third target unavailable")
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
        )

        runtime.use {
            val failed = it.startTargets(
                targets = emptyList(),
                bypassLan = false,
                targetFactories = listOf(
                    PolicyTunTargetFactory("masque") { first },
                    PolicyTunTargetFactory("opera") { second },
                    PolicyTunTargetFactory("warp") { throw startupFailure },
                ),
            ).get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(failed.cleanupComplete)
            assertSame(startupFailure, failed.failure)
            assertEquals(listOf("opera", "masque"), events)
            assertEquals(2, startupFailure.suppressed.size)
            assertEquals(DesktopVpnController.State.FAILED, it.snapshot().state)

            assertEquals(listOf("masque", "opera"), it.snapshot().reservedEngineIds)

            val replacement = DesktopPolicyRuntimeTestTarget("warp", 24003, events)
            fun startReplacement() = it.startTargets(listOf(replacement), false).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, startReplacement())
            assertFalse(it.stopAndClose())
            assertEquals(listOf("opera", "masque", "opera", "masque"), events)
            assertEquals(DesktopVpnController.State.FAILED, it.snapshot().state)
            assertEquals(listOf("opera"), it.snapshot().reservedEngineIds)
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, startReplacement())

            assertTrue(it.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(listOf("opera", "masque", "opera", "masque", "opera"), events)
            assertEquals(2, first.attempts)
            assertEquals(3, second.attempts)
            assertNull(it.snapshot().errorMessage)
            assertEquals(DesktopVpnController.State.STOPPED, it.snapshot().state)
            assertTrue(it.snapshot().reservedEngineIds.isEmpty())
            assertEquals(DesktopProxyConnection.StartOutcome.Started, startReplacement())
            assertTrue(it.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(1, replacement.closeCount.get())
        }
    }

    private class RetainedTarget(
        id: String,
        port: Int,
        private val events: MutableList<String>,
        private val failures: Int,
    ) : PolicyTunTarget by DesktopPolicyRuntimeTestTarget(id, port, events) {
        var attempts = 0
            private set

        override fun close() {
            events += engineId
            if (++attempts <= failures) throw IOException("$engineId is busy")
        }
    }
}
