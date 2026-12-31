package ru.ozero.desktop

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.PolicyNetworkRecovery
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopPolicyRecheckTest {
    @TempDir
    lateinit var directory: Path
    private val events = mutableListOf<String>()
    private val verified = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))

    private fun runtime() = DesktopPolicyRuntime(
        policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
        runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
    )

    private fun DesktopPolicyRuntime.start(): DesktopPolicyRuntime.PolicySession {
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val started = startTargets(emptyList(), false, listOf(PolicyTunTargetFactory("masque") { target }))
        assertEquals(DesktopProxyConnection.StartOutcome.Started, started.get(5, TimeUnit.SECONDS))
        val session = checkNotNull(currentPolicySession)
        assertTrue(markVerified(session, this@DesktopPolicyRecheckTest.verified))
        return session
    }

    private fun DesktopPolicyRuntime.scheduleTestRecheck(probe: DesktopPolicyProbe, scope: CoroutineScope): Job? =
        schedulePolicyRecheck(probe, scope) { listOf("physical-route") }

    @Test
    fun `failed startup verification cannot publish a verified session`() {
        runtime().use { runtime ->
            val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
            val started = runtime.startTargets(emptyList(), false, listOf(PolicyTunTargetFactory("masque") { target }))
            assertEquals(DesktopProxyConnection.StartOutcome.Started, started.get(5, TimeUnit.SECONDS))
            val session = checkNotNull(runtime.currentPolicySession)
            assertFalse(runtime.markVerified(session, LinuxPolicyProbeResult.Failed("DNS failed")))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertNull(session.probeResult)
            assertFalse(events.contains("routes:close"))
            assertTrue(runtime.markVerified(session, verified))
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
        }
    }

    @Test
    fun `a newer network change rejects an in flight result and schedules only one probe at a time`() =
        runBlocking {
            runtime().use { runtime ->
                val session = runtime.start()
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val published = mutableListOf<LinuxPolicyProbeResult>()
                val probe = DesktopPolicyProbe {
                    entered.complete(Unit)
                    release.await()
                    verified
                }
                assertNull(runtime.scheduleTestRecheck(probe, this))
                runtime.networkChanged()
                val first = checkNotNull(
                    runtime.schedulePolicyRecheck(
                        probe, this, onResult = { published.add(it) }, physicalNetwork = { listOf("physical-route") },
                    )
                )
                try {
                    withTimeout(5_000) { entered.await() }
                    runtime.networkChanged()
                    assertNull(runtime.scheduleTestRecheck(probe, this))
                } finally {
                    release.complete(Unit)
                }
                withTimeout(5_000) { first.join() }
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
                assertTrue(published.isEmpty(), "stale probe must not publish its result")
                val second = checkNotNull(
                    runtime.schedulePolicyRecheck(
                        DesktopPolicyProbe { verified }, this, onResult = { published.add(it) },
                        physicalNetwork = { listOf("physical-route") },
                    )
                )
                withTimeout(5_000) { second.join() }
                assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
                assertEquals(listOf(verified), published)
                assertEquals(PolicyNetworkRecovery.NONE, session.networkRecovery)
                assertFalse(events.contains("routes:close"))
            }
        }

    @Test
    fun `probe failure leaves routes active and records unavailable evidence`() = runBlocking {
        runtime().use { runtime ->
            val session = runtime.start()
            runtime.networkChanged()
            assertEquals(PolicyNetworkRecovery.RECOVERING, session.networkRecovery)
            val task = checkNotNull(runtime.scheduleTestRecheck(DesktopPolicyProbe { error("offline") }, this))
            withTimeout(5_000) { task.join() }
            assertTrue(session.probeResult is LinuxPolicyProbeResult.Unavailable)
            assertEquals(PolicyNetworkRecovery.RECOVERING, session.networkRecovery)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `accepted unavailable result is passed to the result handler`() = runBlocking {
        runtime().use { runtime ->
            val session = runtime.start()
            runtime.networkChanged()
            val unavailable = LinuxPolicyProbeResult.Unavailable("temporarily offline")
            val published = mutableListOf<LinuxPolicyProbeResult>()
            val task = checkNotNull(
                runtime.schedulePolicyRecheck(
                    DesktopPolicyProbe { unavailable }, this, onResult = { published.add(it) },
                    physicalNetwork = { listOf("physical-route") },
                )
            )
            withTimeout(5_000) { task.join() }
            assertEquals(listOf(unavailable), published)
            assertEquals(unavailable, session.probeResult)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
        }
    }

    @Test
    fun `a probe timeout records unavailable evidence while the session remains active`() = runBlocking {
        runtime().use { runtime ->
            val session = runtime.start()
            runtime.networkChanged()
            val probe = DesktopPolicyProbe { withTimeout(0L) { verified } }
            val task = checkNotNull(runtime.scheduleTestRecheck(probe, this))
            withTimeout(5_000) { task.join() }
            assertFalse(task.isCancelled)
            assertTrue(session.probeResult is LinuxPolicyProbeResult.Unavailable)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `missing physical network does not probe or publish verification`() = runBlocking {
        runtime().use { runtime ->
            val session = runtime.start()
            runtime.networkChanged()
            var calls = 0
            val probe = DesktopPolicyProbe {
                calls++
                verified
            }
            val task = checkNotNull(runtime.schedulePolicyRecheck(probe, this) { null })
            withTimeout(5_000) { task.join() }
            assertEquals(0, calls)
            assertTrue(session.probeResult is LinuxPolicyProbeResult.Unavailable)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `physical network change rejects a successful probe`() = runBlocking {
        runtime().use { runtime ->
            val session = runtime.start()
            runtime.networkChanged()
            var reads = 0
            val task = checkNotNull(
                runtime.schedulePolicyRecheck(DesktopPolicyProbe { verified }, this) {
                    if (reads++ == 0) listOf("old-network") else listOf("new-network")
                },
            )
            withTimeout(5_000) { task.join() }
            assertEquals(2, reads)
            assertTrue(session.probeResult is LinuxPolicyProbeResult.Unavailable)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `cancelled probe cannot publish success even if it catches cancellation`() = runBlocking {
        runtime().use { runtime ->
            val session = runtime.start()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            runtime.networkChanged()
            val probe = DesktopPolicyProbe {
                entered.complete(Unit)
                try {
                    release.await()
                } catch (_: CancellationException) {
                    // Simulate a probe that returns after cancellation.
                }
                verified
            }
            val task = checkNotNull(runtime.scheduleTestRecheck(probe, this))
            try {
                withTimeout(5_000) { entered.await() }
                task.cancel()
                withTimeout(5_000) { task.join() }
                assertTrue(task.isCancelled)
                assertTrue(session.probeResult is LinuxPolicyProbeResult.Unavailable)
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
                assertFalse(events.contains("routes:close"))
            } finally {
                release.complete(Unit)
                task.cancel()
            }
        }
    }
}
