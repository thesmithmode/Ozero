package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopPolicyRuntimeOverlappingEvidenceTest {
    @TempDir
    lateinit var directory: Path
    private val events = mutableListOf<String>()
    private val verified = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))

    private fun runtime() = DesktopPolicyRuntime(
        policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
        runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
    )

    private fun DesktopPolicyRuntime.start(revision: () -> String?): DesktopPolicyRuntime.PolicySession {
        val base = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val target = object : PolicyTunTarget by base {
            override fun revisionReader(): () -> String? = revision
        }
        val outcome = startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
        assertEquals(DesktopProxyConnection.StartOutcome.Started, outcome)
        val session = checkNotNull(currentPolicySession)
        val startup = Job()
        assertTrue(attachProbe(session, startup))
        startup.complete()
        assertTrue(markVerified(session, verified))
        assertEquals(DesktopVpnController.State.VERIFIED, snapshot().state)
        return session
    }

    @Test
    fun `revision and network changes invalidate each other's in-flight proof`() {
        runtime().use { runtime ->
            var revision = "first"
            val session = runtime.start { revision }

            runtime.networkChanged()
            val oldRevision = Job()
            assertTrue(runtime.recheck(session, oldRevision))
            revision = "second"
            runtime.completeRecheck(session, oldRevision, verified)
            oldRevision.complete()
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)

            val oldNetwork = Job()
            assertTrue(runtime.recheck(session, oldNetwork))
            runtime.networkChanged()
            runtime.completeRecheck(session, oldNetwork, verified)
            oldNetwork.complete()
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)

            val current = Job()
            assertTrue(runtime.recheck(session, current))
            runtime.completeRecheck(session, current, verified)
            current.complete()
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            assertFalse(runtime.recheck(session))
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `unreadable revision prevents network proof until the revision returns`() {
        runtime().use { runtime ->
            var revision: String? = "first"
            val session = runtime.start { revision }

            runtime.networkChanged()
            val probe = Job()
            assertTrue(runtime.recheck(session, probe))
            revision = null
            runtime.completeRecheck(session, probe, verified)
            probe.complete()
            assertFalse(runtime.recheck(session))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)

            revision = "first"
            val retry = Job()
            assertTrue(runtime.recheck(session, retry))
            runtime.completeRecheck(session, retry, verified)
            retry.complete()
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `network change during startup requires fresh traffic evidence`() {
        runtime().use { runtime ->
            val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
            val outcome = runtime.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, outcome)
            val session = checkNotNull(runtime.currentPolicySession)
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))

            runtime.networkChanged()
            startup.complete()
            assertFalse(runtime.recheck(session))
            val early = Job()
            assertFalse(runtime.recheck(session, early))
            early.cancel()
            assertTrue(runtime.markVerified(session, verified))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)

            val stale = Job()
            assertTrue(runtime.recheck(session, stale))
            runtime.networkChanged()
            runtime.completeRecheck(session, stale, verified)
            stale.complete()
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)

            val current = Job()
            assertTrue(runtime.recheck(session, current))
            runtime.completeRecheck(session, current, verified)
            current.complete()
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `cancelled recheck cannot restore verification`() {
        runtime().use { runtime ->
            val session = runtime.start { "current" }
            runtime.networkChanged()
            val cancelled = Job()
            assertTrue(runtime.recheck(session, cancelled))
            assertTrue(runtime.cancelConnect())
            assertTrue(cancelled.isCancelled)

            val evidence = session.evidence
            runtime.completeRecheck(session, cancelled, verified)
            assertEquals(evidence, session.evidence)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)

            val current = Job()
            assertTrue(runtime.recheck(session, current))
            runtime.completeRecheck(session, current, verified)
            current.complete()
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `network changes while stopped cannot carry proof into a replacement session`() {
        runtime().use { runtime ->
            runtime.networkChanged()
            val previous = runtime.start { "first" }
            runtime.networkChanged()
            val oldProbe = Job()
            assertTrue(runtime.recheck(previous, oldProbe))
            assertTrue(runtime.disconnectSession(previous).get(5, TimeUnit.SECONDS))
            assertTrue(oldProbe.isCancelled)

            runtime.networkChanged()
            val current = runtime.start { "first" }
            runtime.completeRecheck(previous, oldProbe, verified)
            runtime.completeRecheck(current, oldProbe, verified)
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)

            runtime.networkChanged()
            runtime.completeRecheck(current, oldProbe, verified)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            val fresh = Job()
            assertTrue(runtime.recheck(current, fresh))
            runtime.completeRecheck(current, fresh, verified)
            fresh.complete()
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
        }
    }
}
