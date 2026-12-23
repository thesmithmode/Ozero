package ru.ozero.desktop.engines.singbox

import java.io.IOException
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

class DesktopPolicyRuntimeReaderFailureTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `failed or missing startup evidence cannot verify a guarded session`() {
        val events = mutableListOf<String>()
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val guarded = object : PolicyTunTarget by target {
            override fun revisionReader(): () -> String? = { "first" }
        }
        DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
        ).use { runtime ->
            val start = runtime.startTargets(listOf(guarded), false)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, start.get(5, TimeUnit.SECONDS))
            val session = checkNotNull(runtime.currentPolicySession)
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            startup.complete()
            assertFalse(runtime.markVerified(session, LinuxPolicyProbeResult.Failed("offline")))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertTrue(runtime.markVerified(session))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            val verified = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))
            assertTrue(runtime.markVerified(session, verified))
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
        }
    }

    @Test
    fun `verification without a session cannot bypass revision or network evidence`() {
        for (guarded in listOf(false, true)) {
            val events = mutableListOf<String>()
            val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
            val selected = object : PolicyTunTarget by target {
                override fun revisionReader(): (() -> String?)? = if (guarded) ({ "first" }) else null
            }
            DesktopPolicyRuntime(
                policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
                runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
            ).use { runtime ->
                assertEquals(
                    DesktopProxyConnection.StartOutcome.Started,
                    runtime.startTargets(listOf(selected), false).get(5, TimeUnit.SECONDS),
                )
                val session = checkNotNull(runtime.currentPolicySession)
                val startup = Job()
                assertTrue(runtime.attachProbe(session, startup))
                startup.complete()
                if (guarded) assertFalse(runtime.markVerified()) else assertTrue(runtime.markVerified())
                val verified = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))
                assertTrue(runtime.markVerified(session, verified))
                runtime.networkChanged()
                assertFalse(runtime.markVerified())
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
                val retry = Job()
                assertTrue(runtime.recheck(session, retry))
                runtime.completeRecheck(session, retry, verified)
                retry.complete()
                assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
                assertFalse(events.contains("routes:close"))
            }
        }
    }

    @Test
    fun `a reader exception during startup or recheck fails closed and permits later proof`() {
        val events = mutableListOf<String>()
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        var readable = false
        val guarded = object : PolicyTunTarget by target {
            override fun revisionReader(): () -> String? = {
                if (!readable) throw IOException("Revision unavailable")
                "first"
            }
        }
        DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
        ).use { runtime ->
            val start = runtime.startTargets(listOf(guarded), false)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, start.get(5, TimeUnit.SECONDS))
            val session = checkNotNull(runtime.currentPolicySession)
            val result = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))
            val startup = Job()
            assertTrue(runtime.attachProbe(session, startup))
            startup.complete()
            readable = true
            assertTrue(runtime.markVerified(session, result))
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)

            val retry = Job()
            assertTrue(runtime.recheck(session, retry))
            readable = false
            runtime.completeRecheck(session, retry, result)
            retry.complete()
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertFalse(runtime.recheck(session))

            readable = true
            val recovery = Job()
            assertTrue(runtime.recheck(session, recovery))
            runtime.completeRecheck(session, recovery, result)
            recovery.complete()
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            assertFalse(events.contains("routes:close"))
        }
    }
}
