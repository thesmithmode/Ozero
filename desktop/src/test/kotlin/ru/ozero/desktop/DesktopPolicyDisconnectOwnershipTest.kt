package ru.ozero.desktop

import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopPolicyDisconnectOwnershipTest {
    @TempDir
    lateinit var directory: Path

    private val events = CopyOnWriteArrayList<String>()

    private fun runtime() = DesktopPolicyRuntime(
        policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
        runnerFactory = { desktopPolicyRuntimeFakeRunner(directory, events) },
    )

    private fun start(
        runtime: DesktopPolicyRuntime,
        id: String,
        failClose: Boolean = false,
    ): DesktopPolicyRuntime.PolicySession {
        val target = DesktopPolicyRuntimeTestTarget(id, 24001, events, failFirstClose = failClose)
        assertEquals(
            DesktopProxyConnection.StartOutcome.Started,
            runtime.startTargets(listOf(target), bypassLan = false).get(5, TimeUnit.SECONDS),
        )
        return checkNotNull(runtime.currentPolicySession)
    }

    private fun owner(stops: MutableList<String>, id: String): DesktopEngineSwitch.Session {
        var state = DesktopVpnController.State.VERIFIED
        return DesktopEngineSwitch.Session(
            readState = { state },
            cancelStart = { error("Unexpected cancellation") },
            stop = {
                stops += id
                state = DesktopVpnController.State.STOPPED
            },
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["WARP", "FPTN", "URNETWORK"])
    fun `only the current policy owner is stopped after routes are released`(id: String) = runBlocking {
        runtime().use { runtime ->
            val session = start(runtime, id.lowercase())
            val stops = mutableListOf<String>()
            val owners = mapOf(id to owner(stops, id))
            val engineSwitch = DesktopEngineSwitch()
            var cleaned = false

            assertTrue(
                disconnectDesktopStartupOwner(runtime, session, "WARP", "other", engineSwitch, emptyMap()) {
                    cleaned = true
                },
            )
            assertSame(session, runtime.currentPolicySession)
            assertTrue(stops.isEmpty())
            assertFalse(cleaned)

            assertTrue(
                disconnectDesktopStartupOwner(runtime, session, id, id.lowercase(), engineSwitch, owners) {
                    cleaned = true
                },
            )
            assertTrue(cleaned)
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertEquals(listOf(id), stops)
            assertEquals(1, events.count { it == "routes:close" })
        }
    }

    @Test
    fun `cancelling the caller does not abandon confirmed owner cleanup`() = runBlocking {
        runtime().use { runtime ->
            val session = start(runtime, "warp")
            val entered = CountDownLatch(1)
            val release = CompletableDeferred<Unit>()
            var state = DesktopVpnController.State.VERIFIED
            var cleaned = false
            val owner = DesktopEngineSwitch.Session(
                readState = { state },
                cancelStart = { error("Unexpected cancellation") },
                stop = {
                    entered.countDown()
                    release.await()
                    state = DesktopVpnController.State.STOPPED
                },
            )
            val job = launch(Dispatchers.Default) {
                disconnectDesktopStartupOwner(
                    runtime, session, "WARP", "warp", DesktopEngineSwitch(), mapOf("WARP" to owner),
                ) {
                    cleaned = true
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            job.cancel()
            release.complete(Unit)
            job.join()
            assertTrue(cleaned)
            assertEquals(DesktopVpnController.State.STOPPED, state)
            assertEquals(1, events.count { it == "routes:close" })
        }
    }

    @Test
    fun `failed policy cleanup does not stop the engine underneath its routes`() = runBlocking {
        runtime().use { runtime ->
            val session = start(runtime, "fptn", failClose = true)
            val stops = mutableListOf<String>()
            val owners = mapOf("FPTN" to owner(stops, "FPTN"))
            val engineSwitch = DesktopEngineSwitch()

            var cleaned = false
            assertFalse(
                disconnectDesktopStartupOwner(runtime, session, "FPTN", "fptn", engineSwitch, owners) {
                    cleaned = true
                },
            )
            assertFalse(cleaned)
            assertTrue(stops.isEmpty())
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `stale session of the same engine cannot claim cleanup`() = runBlocking {
        runtime().use { runtime ->
            val stale = start(runtime, "singbox")
            assertTrue(runtime.disconnectSession(stale).get(5, TimeUnit.SECONDS))
            val current = start(runtime, "singbox")
            var cleaned = false
            assertFalse(
                disconnectDesktopStartupOwner(
                    runtime, stale, "SINGBOX", "singbox", DesktopEngineSwitch(), emptyMap(),
                ) {
                    cleaned = true
                },
            )
            assertFalse(cleaned)
            assertSame(current, runtime.currentPolicySession)
        }
    }

    @Test
    fun `standalone ByeDPI stops its owner without a policy session`() = runBlocking {
        runtime().use { runtime ->
            val stops = mutableListOf<String>()
            val owners = mapOf("BYEDPI" to owner(stops, "BYEDPI"))
            assertTrue(disconnectDesktopStartupOwner(runtime, null, "BYEDPI", null, DesktopEngineSwitch(), owners))
            assertEquals(listOf("BYEDPI"), stops)
        }
    }

    @Test
    fun `probe exception marks the captured session unverified without tearing it down`() = runBlocking {
        runtime().use { runtime ->
            val session = start(runtime, "singbox")
            var observed: LinuxPolicyProbeResult? = null
            val outcome = finalizeDesktopPolicyStart(
                runtime = runtime,
                expectedPolicyEngineId = "singbox",
                probe = DesktopPolicyProbe { throw IllegalStateException("probe failed") },
                advance = { captured, result -> runtime.markVerified(captured, result) },
                disconnect = { error("Unexpected disconnect") },
                onActive = { observed = it },
            )
            assertEquals(DesktopEngineStartOutcome.Started, outcome)
            assertEquals(
                LinuxPolicyProbeResult.Unavailable("Не удалось проверить доступ в интернет."),
                observed,
            )
            assertSame(session, runtime.currentPolicySession)
            assertEquals(observed, session.probeResult)
            assertTrue("routes:close" !in events)
        }
    }
}
