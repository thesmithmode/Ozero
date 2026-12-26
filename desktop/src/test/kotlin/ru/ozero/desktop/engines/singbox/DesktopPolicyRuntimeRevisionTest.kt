package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopPolicyRuntimeRevisionTest {
    @TempDir
    lateinit var directory: Path
    private val events = mutableListOf<String>()
    private val result = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))

    private fun runtime() = DesktopPolicyRuntime(
        policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
        runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
    )

    private fun DesktopPolicyRuntime.start(revision: () -> String?): DesktopPolicyRuntime.PolicySession {
        val base = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val target = object : PolicyTunTarget by base {
            override fun revisionReader(): () -> String? = revision
        }
        val started = startTargets(emptyList(), false, listOf(PolicyTunTargetFactory("masque") { target }))
        assertEquals(DesktopProxyConnection.StartOutcome.Started, started.get(5, TimeUnit.SECONDS))
        return checkNotNull(currentPolicySession)
    }

    @Test
    fun `a previous session cannot claim probes or disconnect its replacement`() {
        runtime().use { runtime ->
            val first = runtime.start { "first" }
            val startup = Job()
            assertTrue(runtime.attachProbe(first, startup))
            assertFalse(runtime.attachProbe(first, Job()))
            startup.complete()
            assertTrue(runtime.markVerified(first, result))
            assertTrue(runtime.ownsVerifiedEvidence(first, "masque", result))
            assertFalse(runtime.ownsVerifiedEvidence(first, "warp", result))
            assertFalse(runtime.ownsVerifiedEvidence(first, "masque", result.copy()))
            assertFalse(runtime.attachProbe(first, Job()))
            assertTrue(runtime.disconnectSession(first).get(5, TimeUnit.SECONDS))

            val second = runtime.start { "second" }
            assertFalse(runtime.ownsVerifiedEvidence(first, "masque", result))
            assertFalse(runtime.ownsVerifiedEvidence(second, "masque", result))
            assertFalse(runtime.attachProbe(first, Job()))
            assertFalse(runtime.markVerified(first, result))
            assertFalse(runtime.recheck(first, Job()))
            assertFalse(runtime.disconnectSession(first).get(5, TimeUnit.SECONDS))
            runtime.completeRecheck(first, startup, result)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)

            val nextProbe = Job()
            assertTrue(runtime.attachProbe(second, nextProbe))
            nextProbe.complete()
            assertTrue(runtime.markVerified(second, result))
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
        }
    }

    @Test
    fun `a changed revision invalidates proof and late probes cannot restore it`() {
        runtime().use { runtime ->
            var revision: String? = "first"
            val session = runtime.start { revision }
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            startup.complete()
            assertTrue(runtime.markVerified(session, result))
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            val initialSnapshot = runtime.snapshot()

            revision = null
            assertFalse(runtime.recheck(session))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            revision = "second"
            assertTrue(runtime.recheck(session))
            val second = Job()
            assertTrue(runtime.recheck(session, second))
            assertFalse(runtime.recheck(session, Job()))
            revision = "third"
            runtime.completeRecheck(session, second, result)
            second.complete()
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertTrue(runtime.recheck(session))
            val third = Job()
            assertTrue(runtime.recheck(session, third))
            runtime.completeRecheck(session, third, result)
            third.complete()
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            assertNotEquals(initialSnapshot, runtime.snapshot())
            assertNotEquals(initialSnapshot.policyProofGeneration, runtime.snapshot().policyProofGeneration)
            assertFalse(runtime.recheck(session))
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `startup changes and failed rechecks leave routes active and bound retries`() {
        runtime().use { runtime ->
            var revision = "first"
            val session = runtime.start { revision }
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            revision = "second"
            startup.complete()
            assertTrue(runtime.markVerified(session, result))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            repeat(3) { index ->
                revision = "revision-$index"
                val job = Job()
                assertTrue(runtime.recheck(session, job))
                runtime.completeRecheck(session, job, LinuxPolicyProbeResult.Failed("offline"))
                job.complete()
                assertFalse(runtime.recheck(session))
            }
            revision = "another"
            assertFalse(runtime.recheck(session))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `disconnect cancels recheck and ignores its late result`() {
        runtime().use { runtime ->
            var revision = "first"
            val session = runtime.start { revision }
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            startup.complete()
            assertTrue(runtime.markVerified(session, result))
            revision = "second"
            val job = Job()
            assertTrue(runtime.recheck(session, job))
            assertTrue(runtime.disconnectSession(session).get(5, TimeUnit.SECONDS))
            assertTrue(job.isCancelled)
            runtime.completeRecheck(session, job, result)
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertFalse(runtime.recheck(session))
        }
    }

    @Test
    fun `a temporarily unreadable revision can be checked again when it returns`() {
        runtime().use { runtime ->
            var revision: String? = "first"
            val session = runtime.start { revision }
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            startup.complete()
            assertTrue(runtime.markVerified(session, result))
            revision = null
            assertFalse(runtime.recheck(session))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            revision = "first"
            assertTrue(runtime.recheck(session))
            val retry = Job()
            assertTrue(runtime.recheck(session, retry))
            runtime.completeRecheck(session, Job(), result)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            runtime.completeRecheck(session, retry, result)
            retry.complete()
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
        }
    }

    @Test
    fun `missing proof at startup does not mark a revision guarded session verified`() {
        runtime().use { runtime ->
            val session = runtime.start { "first" }
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            startup.complete()
            assertTrue(runtime.markVerified(session, LinuxPolicyProbeResult.Unavailable("offline")))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertFalse(runtime.recheck(session))
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `a revision lost during a recheck can be verified when it returns`() {
        runtime().use { runtime ->
            var revision: String? = "first"
            val session = runtime.start { revision }
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            startup.complete()
            assertTrue(runtime.markVerified(session, result))
            revision = "second"
            val retry = Job()
            assertTrue(runtime.recheck(session, retry))
            revision = null
            runtime.completeRecheck(session, retry, result)
            retry.complete()
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            revision = "second"
            assertTrue(runtime.recheck(session))
        }
    }

    @Test
    fun `a primary probe cannot verify an additional masque target`() {
        runtime().use { runtime ->
            var revision = "first"
            val primary = DesktopPolicyRuntimeTestTarget("primary", 24001, events)
            val base = DesktopPolicyRuntimeTestTarget("masque", 24002, events)
            val secondary = object : PolicyTunTarget by base {
                override fun revisionReader(): () -> String? = { revision }
            }
            val started = runtime.startTargets(listOf(primary, secondary), false)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, started.get(5, TimeUnit.SECONDS))
            val session = checkNotNull(runtime.currentPolicySession)
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            startup.complete()
            assertTrue(runtime.markVerified(session, result))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            revision = "second"
            assertFalse(runtime.recheck(session))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `network changes preserve routes and reject stale traffic results`() {
        runtime().use { runtime ->
            val session = runtime.start { "first" }
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            startup.complete()
            assertTrue(runtime.markVerified(session, result))

            runtime.networkChanged()
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            val offline = Job()
            assertTrue(runtime.recheck(session, offline))
            runtime.networkChanged()
            runtime.completeRecheck(session, offline, result)
            offline.complete()
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)

            val online = Job()
            assertTrue(runtime.recheck(session, online))
            runtime.completeRecheck(session, online, result)
            online.complete()
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            assertFalse(runtime.recheck(session))
            assertFalse(events.contains("routes:close"))
        }
    }

    @Test
    fun `network change during startup requires fresh traffic proof`() {
        runtime().use { runtime ->
            val session = runtime.start { "first" }
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            runtime.networkChanged()
            startup.complete()
            assertTrue(runtime.markVerified(session, result))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            val retry = Job()
            assertTrue(runtime.recheck(session, retry))
            assertTrue(runtime.disconnectSession(session).get(5, TimeUnit.SECONDS))
            assertTrue(retry.isCancelled)
            runtime.completeRecheck(session, retry, result)
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
        }
    }
}
