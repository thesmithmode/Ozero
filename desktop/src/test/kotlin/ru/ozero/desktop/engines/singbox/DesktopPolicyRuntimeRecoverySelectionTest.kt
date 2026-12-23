package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection.StartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopPolicyRuntimeRecoverySelectionTest {
    @TempDir
    lateinit var directory: Path
    private val events = mutableListOf<String>()

    private fun runtime(owner: AutoCloseable? = null) = DesktopPolicyRuntime(
        policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
        cancelPendingStarts = {},
        runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events, owner) },
    )

    private fun target() = DesktopPolicyRuntimeTestTarget("masque", 24001, events)

    private fun DesktopPolicyRuntime.start(target: PolicyTunTarget, ipv6: Boolean = true) =
        startTargets(listOf(target), false, ipv6Enabled = ipv6).get(5, TimeUnit.SECONDS)

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an abandoned shutdown wait never releases a blocked owner and close can be retried`(interrupt: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owned = target()
        val replacement = target()
        val blockedOwner = AutoCloseable {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        runtime(blockedOwner).use { runtime ->
            try {
                assertEquals(StartOutcome.Started, runtime.start(owned))
                val disconnect = runtime.disconnect()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertShutdownWaitAbandoned(runtime, interrupt)
                assertFalse(disconnect.isDone)
                assertEquals(State.STOPPING, runtime.snapshot().state)
                assertEquals(StartOutcome.Rejected, runtime.start(replacement))
                assertEquals(0, replacement.closeCount.get())
                release.countDown()
                assertTrue(disconnect.get(5, TimeUnit.SECONDS))
                assertEquals(1, owned.closeCount.get())
                assertTrue(runtime.stopAndClose())
                assertEquals(StartOutcome.Rejected, runtime.start(replacement))
                assertEquals(0, replacement.closeCount.get())
            } finally {
                release.countDown()
            }
        }
    }

    private fun assertShutdownWaitAbandoned(runtime: DesktopPolicyRuntime, interrupt: Boolean) {
        if (!interrupt) {
            assertFalse(runtime.stopAndClose(0))
            return
        }
        Thread.currentThread().interrupt()
        try {
            assertFalse(runtime.stopAndClose(5))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `a late successful recheck cannot resurrect a failed target or authorize takeover`() {
        val owned = target()
        val exit = CompletableFuture<Int>()
        val monitored = object : PolicyTunTarget by owned {
            override fun exitSignal() = exit
        }
        runtime().use { runtime ->
            assertEquals(StartOutcome.Started, runtime.start(monitored))
            val session = checkNotNull(runtime.currentPolicySession)
            val success = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))
            assertTrue(runtime.markVerified(session, success))
            runtime.networkChanged()
            val retry = Job()
            assertTrue(runtime.recheck(session, retry))
            val beforeExit = session.evidence
            exit.complete(23)
            runtime.networkChanged()
            runtime.completeRecheck(session, retry, success)
            retry.complete()
            assertFalse(runtime.recheck(session))
            var prepared = false
            val takeover = runtime.disconnectSessionForTakeover(session) {
                prepared = true
                true
            }
            assertNull(takeover)
            assertFalse(prepared)
            assertSame(beforeExit, session.evidence)
            assertEquals(State.FAILED, runtime.snapshot().state)
            assertNull(runtime.snapshot().activeProxyEndpoint)
            assertEquals(0, owned.closeCount.get())
            assertFalse("routes:close" in events)
            assertTrue(runtime.disconnectSession(session).get(5, TimeUnit.SECONDS))
            assertEquals(1, owned.closeCount.get())
            assertEquals(1, events.count { it == "routes:close" })
        }
    }

    @Test
    fun `reconnecting distinguishes an engine IPv4 fallback from the user's IPv6 preference`() {
        runtime().use { runtime ->
            for ((requested, supported) in listOf(true to false, false to false, true to true)) {
                val peer = object : PolicyTunTarget by target() {
                    override val supportsIpv6 = supported
                }
                assertEquals(StartOutcome.Started, runtime.start(peer, ipv6 = requested))
                val session = checkNotNull(runtime.currentPolicySession)
                assertEquals(requested && !supported, session.ipv4Only)
                assertTrue(runtime.disconnectSession(session).get(5, TimeUnit.SECONDS))
            }
        }
    }
}
