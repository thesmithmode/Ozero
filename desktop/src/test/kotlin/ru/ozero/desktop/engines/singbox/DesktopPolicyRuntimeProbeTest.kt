package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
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

class DesktopPolicyRuntimeProbeTest {
    @TempDir
    lateinit var directory: Path
    private val events = mutableListOf<String>()

    private fun runtime() = DesktopPolicyRuntime(
        policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
        runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
    )

    private fun DesktopPolicyRuntime.startSession(): DesktopPolicyRuntime.PolicySession {
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val start = startTargets(emptyList(), false, listOf(PolicyTunTargetFactory(target.engineId) { target }))
        assertEquals(DesktopProxyConnection.StartOutcome.Started, start.get(5, TimeUnit.SECONDS))
        return checkNotNull(currentPolicySession)
    }

    @Test
    fun `only the owning engine can disconnect its policy session`() {
        runtime().use { runtime ->
            assertNull(runtime.disconnectIfOwnedBy("masque"))
            val session = runtime.startSession()
            assertNull(runtime.disconnectIfOwnedBy("opera"))
            assertSame(session, runtime.currentPolicySession)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)

            val stopped = checkNotNull(runtime.disconnectIfOwnedBy("masque"))
            assertTrue(stopped.get(5, TimeUnit.SECONDS))
            assertNull(runtime.currentPolicySession)
            assertNull(runtime.disconnectIfOwnedBy("masque"))
            assertEquals(1, events.count { it == "routes:close" })
        }
    }

    @Test
    fun `cancel before a registered lazy probe starts prevents its verifier from running`() = runBlocking {
        runtime().use { runtime ->
            val session = runtime.startSession()
            var ran = false
            val probe = launch(start = CoroutineStart.LAZY) { ran = true }
            try {
                assertTrue(runtime.attachProbe(session, probe))
                assertFalse(probe.isActive)
                assertTrue(runtime.cancelConnect())
                assertFalse(probe.start())
                probe.join()
                assertTrue(probe.isCancelled)
                assertFalse(ran)
                assertFalse(runtime.cancelConnect())
                assertTrue(runtime.disconnectSession(session).get(5, TimeUnit.SECONDS))
                assertEquals(1, events.count { it == "routes:close" })
            } finally {
                probe.cancel()
            }
        }
    }

    @Test
    fun `a stale probe cannot verify or stop a reconnect to the same engine`() {
        runtime().use { runtime ->
            val previous = runtime.startSession()
            val probe = Job()
            assertTrue(runtime.attachProbe(previous, probe))
            assertFalse(runtime.attachProbe(previous, probe))
            assertTrue(runtime.cancelConnect())
            assertTrue(probe.isCancelled)
            assertFalse(runtime.cancelConnect())
            assertTrue(runtime.disconnectSession(previous).get(5, TimeUnit.SECONDS))

            val current = runtime.startSession()
            val result = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))
            assertEquals(previous.engineId, current.engineId)
            assertFalse(runtime.attachProbe(previous, probe))
            assertFalse(runtime.markVerified(previous, result))
            assertFalse(runtime.disconnectSession(previous).get(5, TimeUnit.SECONDS))
            assertFalse(runtime.markVerified(current, LinuxPolicyProbeResult.Failed("offline")))
            assertNull(current.probeResult)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)

            assertTrue(runtime.markVerified(current, result))
            assertSame(result, current.probeResult)
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            assertFalse(runtime.attachProbe(current, probe))
        }
    }

    @Test
    fun `takeover preparation claims only the active session and can refuse cleanup`() {
        runtime().use { runtime ->
            val previous = runtime.startSession()
            assertTrue(runtime.disconnectSession(previous).get(5, TimeUnit.SECONDS))
            val current = runtime.startSession()
            var prepared = 0

            assertNull(
                runtime.disconnectSessionForTakeover(previous) {
                    prepared += 1
                    true
                },
            )
            assertNull(
                runtime.disconnectSessionForTakeover(current) {
                    prepared += 1
                    false
                },
            )
            assertNull(
                runtime.disconnectSessionForTakeover(current) {
                    prepared += 1
                    error("preparation failed")
                },
            )
            assertEquals(2, prepared)
            assertSame(current, runtime.currentPolicySession)

            val stopped = runtime.disconnectSessionForTakeover(current) {
                prepared += 1
                true
            }
            assertTrue(checkNotNull(stopped).get(5, TimeUnit.SECONDS))
            assertEquals(3, prepared)
            assertNull(runtime.currentPolicySession)
            assertNull(runtime.disconnectSessionForTakeover(current) { error("stale session") })
        }
    }

    @Test
    fun `disconnect keeps routes until the cancelled probe finishes cleanup`() = runBlocking {
        runtime().use { runtime ->
            val session = runtime.startSession()
            val release = CompletableDeferred<Unit>()
            val probe = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { release.await() }
                }
            }
            try {
                assertTrue(runtime.attachProbe(session, probe))
                val stopped = runtime.disconnectSession(session)
                assertTrue(probe.isCancelled)
                assertFalse(stopped.isDone)
                assertFalse(events.contains("routes:close"))
                assertEquals(DesktopVpnController.State.STOPPING, runtime.snapshot().state)
                assertFalse(runtime.markVerified())
                assertFalse(runtime.disconnect().get(5, TimeUnit.SECONDS))
                assertNull(runtime.disconnectSessionForTakeover(session) { error("disconnect already pending") })
                assertFalse(runtime.attachProbe(session, probe))
                assertNull(runtime.currentPolicySession)

                release.complete(Unit)
                withTimeout(5000) { probe.join() }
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
}
