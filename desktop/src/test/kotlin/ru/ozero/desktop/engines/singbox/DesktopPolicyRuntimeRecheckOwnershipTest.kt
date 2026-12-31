package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopPolicyRuntimeRecheckOwnershipTest {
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
        val session = checkNotNull(currentPolicySession)
        val startup = Job()
        assertTrue(attachProbe(session, startup))
        startup.complete()
        assertTrue(markVerified(session, result))
        return session
    }

    @Test
    fun `disconnect waits for a cancelled recheck before releasing routes`() = runBlocking {
        runtime().use { runtime ->
            var revision = "first"
            val session = runtime.start { revision }
            revision = "second"
            val release = CompletableDeferred<Unit>()
            val probe = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { release.await() }
                }
            }
            try {
                assertTrue(runtime.recheck(session, probe))
                val stopped = runtime.disconnectSession(session)
                assertTrue(probe.isCancelled)
                assertFalse(stopped.isDone)
                runtime.completeRecheck(session, probe, result)
                assertEquals(DesktopVpnController.State.STOPPING, runtime.snapshot().state)
                assertFalse(events.contains("routes:close"))
                release.complete(Unit)
                withTimeout(5_000) { probe.join() }
                assertTrue(stopped.get(5, TimeUnit.SECONDS))
                assertEquals(1, events.count { it == "routes:close" })
                assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            } finally {
                release.complete(Unit)
                probe.cancel()
                probe.join()
            }
        }
    }

    @Test
    fun `close rejects a completed recheck before disconnect starts`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pending = object : CompletableFuture<Void>() {
            override fun get(timeout: Long, unit: TimeUnit): Void? {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return null
            }
        }
        val runtime = runtime()
        try {
            val session = runtime.start { "first" }
            runtime.networkChanged()
            val probe = Job()
            assertTrue(runtime.recheck(session, probe))
            probe.complete()
            val evidence = session.evidence

            // Hold shutdown at its existing operation wait, after it marks the runtime closed.
            val field = DesktopPolicyRuntime::class.java.getDeclaredField("operations").apply { isAccessible = true }
            val operations = field.get(runtime)
            val track = operations.javaClass.getDeclaredMethod("track", CompletableFuture::class.java)
                .apply { isAccessible = true }
            track.invoke(operations, pending)
            val closing = CompletableFuture.supplyAsync { runtime.stopAndClose() }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertTrue(runtime.isClosedForProbe)
                assertSame(session, runtime.currentPolicySession)
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
                assertFalse(runtime.completeRecheck(session, probe, result))
                assertSame(evidence, session.evidence)
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            } finally {
                release.countDown()
            }
            assertTrue(closing.get(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pending.complete(null)
            runtime.close()
        }
    }

    @Test
    fun `late recheck cannot verify a replacement session using the same engine and revision`() {
        runtime().use { runtime ->
            var revision = "first"
            val previous = runtime.start { revision }
            revision = "second"
            val oldProbe = Job()
            assertTrue(runtime.recheck(previous, oldProbe))
            assertTrue(runtime.disconnectSession(previous).get(5, TimeUnit.SECONDS))
            assertTrue(oldProbe.isCancelled)

            val current = runtime.start { revision }
            assertEquals(previous.engineId, current.engineId)
            revision = "third"
            val currentProbe = Job()
            assertTrue(runtime.recheck(current, currentProbe))
            runtime.completeRecheck(previous, oldProbe, result)
            runtime.completeRecheck(current, oldProbe, result)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            assertSame(current, runtime.currentPolicySession)
            runtime.completeRecheck(current, currentProbe, result)
            currentProbe.complete()
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            assertSame(result, current.probeResult)
            assertNull(runtime.disconnectIfOwnedBy("opera"))
        }
    }
}
