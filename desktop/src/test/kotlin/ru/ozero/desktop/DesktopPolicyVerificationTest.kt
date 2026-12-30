package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.byedpi.startStandaloneByeDpi
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTarget
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction

@Timeout(30)
internal class DesktopPolicyVerificationTest : MainOrchestrationFixture() {
    private val events = CopyOnWriteArrayList<String>()
    private val success = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.3", null, null, null))
    private fun runtime() = DesktopPolicyRuntime(desktopPolicyTestStore()) {
        desktopPolicyRuntimeFakeRunner(home.resolve("policy"), events)
    }

    private fun start(
        runtime: DesktopPolicyRuntime,
        failFirstClose: Boolean = false,
    ): DesktopPolicyRuntime.PolicySession {
        val target = DesktopPolicyRuntimeTestTarget("singbox", 24001, events, failFirstClose = failFirstClose)
        val started = runtime.startTargets(
            listOf(target),
            bypassLan = false,
            dnsServerAddress = "192.0.2.53",
        ).get(5, TimeUnit.SECONDS)
        assertEquals(DesktopProxyConnection.StartOutcome.Started, started)
        return checkNotNull(runtime.currentPolicySession)
    }

    private suspend fun finish(runtime: DesktopPolicyRuntime, probe: DesktopPolicyProbe) =
        finalizeDesktopPolicyStart(
            runtime = runtime,
            expectedPolicyEngineId = "singbox",
            probe = probe,
            advance = { session, result -> runtime.markVerified(session, result) },
            disconnect = { session ->
                disconnectDesktopStartupOwner(runtime, session, "SINGBOX", "singbox", DesktopEngineSwitch(), emptyMap())
            },
            onActive = { events += "active" },
        )

    @Test
    fun `IPv4 only target reports the effective IPv6 restriction`() {
        runtime().use { runtime ->
            val owner = start(runtime)
            assertTrue(owner.ipv4Only)
        }
    }

    @Test
    fun `missing and mismatched policy sessions cancel before probing or tearing down`() = runBlocking {
        runtime().use { runtime ->
            assertEquals(DesktopEngineStartOutcome.Cancelled, finish(runtime) { error("unexpected probe") })
            val current = start(runtime)
            val outcome = finalizeDesktopPolicyStart(
                runtime, "warp", DesktopPolicyProbe { error("unexpected probe") },
                advance = { _, _ -> error("stale activation") },
                disconnect = { error("other owner") },
                onActive = { error("unexpected activation") },
            )
            assertEquals(DesktopEngineStartOutcome.Cancelled, outcome)
            assertSame(current, runtime.currentPolicySession)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `rejected activation reports actual cleanup and skips probes without a policy owner`(
        cleaned: Boolean,
    ) = runBlocking {
        runtime().use { runtime ->
            val current = start(runtime)
            var disconnects = 0
            val outcome = finalizeDesktopPolicyStart(
                runtime, null, DesktopPolicyProbe { error("unexpected probe") },
                advance = { session, result ->
                    assertSame(current, session)
                    assertNull(result)
                    false
                },
                disconnect = {
                    assertSame(current, it)
                    disconnects++
                    cleaned
                },
                onActive = { error("unexpected activation") },
            ) as DesktopEngineStartOutcome.Failed
            assertEquals(1, disconnects)
            assertEquals(cleaned, outcome.cleanupComplete)
            assertEquals("SESSION_NOT_ACTIVE", outcome.errorCode)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `only Auto releases a route whose independent probe endpoints cannot connect`(
        automatic: Boolean,
    ) = runBlocking {
        runtime().use { runtime ->
            val session = start(runtime)
            val unavailable = LinuxPolicyProbeResult.Unavailable(
                "none of the route-bound HTTPS probes connected",
                LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE,
            )
            val outcome = finalizeDesktopPolicyStart(
                runtime = runtime,
                expectedPolicyEngineId = "singbox",
                probe = DesktopPolicyProbe { unavailable },
                advance = { captured, result -> runtime.markVerified(captured, result) },
                disconnect = { captured -> runtime.disconnectSession(checkNotNull(captured)).await() },
                onActive = {},
                retryEndpointFailures = automatic,
            )
            if (automatic) {
                assertTrue(outcome is DesktopEngineStartOutcome.Failed && outcome.cleanupComplete)
                assertNull(runtime.currentPolicySession)
                assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            } else {
                assertEquals(DesktopEngineStartOutcome.Started, outcome)
                assertSame(session, runtime.currentPolicySession)
                assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
                assertEquals(unavailable, session.probeResult)
            }
        }
    }

    @ParameterizedTest
    @EnabledOnOs(OS.LINUX)
    @ValueSource(strings = ["singbox", "warp", "fptn", "urnetwork", "gfvpn", "opera", "masque", "byedpi"])
    fun `unreachable bound endpoints release only the captured policy engine`(engine: String) = runBlocking {
        runtime().use { runtime ->
            val delegate = DesktopPolicyRuntimeTestTarget(engine, 24001, events)
            val target = if (engine == "byedpi") {
                object : PolicyTunTarget by delegate {
                    override val upstreamHosts = emptyList<String>()
                    override val linuxByeDpiLeaseId = "11111111-1111-4111-8111-111111111111"
                }
            } else {
                delegate
            }
            val started = runtime.startTargets(listOf(target), bypassLan = false).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, started)
            val session = checkNotNull(runtime.currentPolicySession)
            val outcome = finalizeDesktopPolicyStart(
                runtime = runtime,
                expectedPolicyEngineId = engine,
                probe = DesktopPolicyProbe {
                    LinuxPolicyProbeResult.Unavailable(
                        "Unreachable", LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE,
                    )
                },
                advance = { captured, result -> runtime.markVerified(captured, result) },
                disconnect = { captured ->
                    assertSame(session, captured)
                    runtime.disconnectSession(checkNotNull(captured)).await()
                },
                onActive = { error("Unreachable HTTPS must not publish success") },
                retryEndpointFailures = true,
            )
            assertTrue(outcome is DesktopEngineStartOutcome.Failed && outcome.cleanupComplete)
            assertNull(runtime.currentPolicySession)
        }
    }

    @Test
    fun `Auto keeps partial bound traffic evidence for static DNS`() = runBlocking {
        runtime().use { runtime ->
            val current = start(runtime)
            val boundTraffic = LinuxPolicyProbeResult.Unavailable(
                "protected traffic confirmed, system DNS not checked",
                LinuxPolicyProbeResult.UnavailableKind.TUNNEL_TRAFFIC_CONFIRMED,
            )
            val result = finalizeDesktopPolicyStart(
                runtime = runtime, expectedPolicyEngineId = "singbox", probe = DesktopPolicyProbe { boundTraffic },
                advance = { captured, proof -> runtime.markVerified(captured, proof) },
                disconnect = { error("No confirmed failure") },
                onActive = {},
                retryEndpointFailures = true,
            )
            assertEquals(DesktopEngineStartOutcome.Started, result)
            assertSame(current, runtime.currentPolicySession)
            assertEquals(boundTraffic, current.probeResult)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
        }
    }

    @Test
    fun `cancelled probe reports failed rollback to prevent automatic fallback`() = runBlocking {
        runtime().use { runtime ->
            val current = start(runtime)
            var disconnected: DesktopPolicyRuntime.PolicySession? = null
            val result = finalizeDesktopPolicyStart(
                runtime, "SingBox", DesktopPolicyProbe { throw java.util.concurrent.CancellationException() },
                advance = { _, _ -> error("cancelled activation") },
                disconnect = {
                    disconnected = it
                    false
                },
                onActive = { error("unexpected activation") },
            ) as DesktopEngineStartOutcome.Failed
            assertSame(current, disconnected)
            assertFalse(result.cleanupComplete)
            assertTrue(result.message.contains("после отмены проверки"))
        }
    }

    @Test
    fun `cancelled probe records cleanup of its own session`() = runBlocking {
        runtime().use { runtime ->
            val current = start(runtime)
            var cleaned = false
            val result = finalizeDesktopPolicyStart(
                runtime, "singbox", DesktopPolicyProbe { throw java.util.concurrent.CancellationException() },
                advance = { _, _ -> error("cancelled activation") },
                disconnect = { session ->
                    assertSame(current, session)
                    disconnectDesktopStartupOwner(
                        runtime, session, "SINGBOX", "singbox", DesktopEngineSwitch(), emptyMap(),
                    ) { cleaned = true }
                },
                onActive = { error("unexpected activation") },
            )
            assertEquals(DesktopEngineStartOutcome.Cancelled, result)
            assertTrue(cleaned)
            assertNull(runtime.currentPolicySession)
            assertEquals(1, events.count { it == "routes:close" })
        }
    }

    @Test
    fun `caller cancellation waits for suspended session cleanup`() = runBlocking {
        runtime().use { runtime ->
            val current = start(runtime)
            val probing = CompletableDeferred<Unit>()
            val cleaning = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val cleanupResult = CompletableDeferred<Result<Boolean>>()
            val pending = async {
                finalizeDesktopPolicyStart(
                    runtime,
                    "singbox",
                    DesktopPolicyProbe {
                        probing.complete(Unit)
                        awaitCancellation()
                    },
                    advance = { _, _ ->
                        events += "unexpected:advance"
                        false
                    },
                    disconnect = { session ->
                        cleaning.complete(Unit)
                        val result = runCatching {
                            assertSame(current, session)
                            withTimeout(5_000) {
                                release.await()
                                runtime.disconnectSession(checkNotNull(session)).await()
                            }
                        }
                        cleanupResult.complete(result)
                        result.getOrDefault(false)
                    },
                    onActive = { events += "unexpected:active" },
                )
            }
            try {
                withTimeout(5_000) { probing.await() }
                pending.cancel()
                withTimeout(5_000) { cleaning.await() }
                assertFalse(pending.isCompleted)
                assertSame(current, runtime.currentPolicySession)
            } finally {
                release.complete(Unit)
            }
            withTimeout(5_000) { pending.join() }
            assertTrue(withTimeout(5_000) { cleanupResult.await() }.getOrThrow())
            assertTrue(pending.isCancelled)
            assertNull(runtime.currentPolicySession)
            assertEquals(1, events.count { it == "routes:close" })
            assertFalse(events.any { it.startsWith("unexpected:") })
        }
    }

    @Test
    fun `clean profile Auto skips unaccepted URnetwork and never treats standalone ByeDPI as an external route`() {
        val preferences = DesktopUserPreferences()
        val readiness = DesktopEngineReadiness(warpSupported = true, byeDpiSupported = true, urNetworkSupported = true)
        val local = DesktopVpnController.State.VERIFIED
        runtime().use { runtime ->
            DesktopAutoConnectCoordinator().use { coordinator ->
                val result = coordinator.connect(
                    priority = preferences.engineAutoPriority,
                    eligible = {
                        readiness.isAvailable(it) && (it != "URNETWORK" || preferences.urNetworkTermsAccepted)
                    },
                    allowFallback = true,
                    start = { engine ->
                        events += engine
                        when (engine) {
                            "WARP" -> CompletableFuture.completedFuture(
                                DesktopEngineStartOutcome.Failed(true, "offline"),
                            )
                            "BYEDPI" -> localStart(runtime)
                            else -> error("Unexpected engine $engine")
                        }
                    },
                ).get(5, TimeUnit.SECONDS)
                assertEquals(DesktopAutoConnectCoordinator.Result.Connected("BYEDPI"), result)
                assertEquals(listOf("WARP", "BYEDPI", "byedpi", "local"), events)
                assertEquals(DesktopHomeAccess.Local, desktopHomeAccess(runtime.snapshot(), local, true, null))
            }
        }
    }

    private fun localStart(runtime: DesktopPolicyRuntime): CompletableFuture<DesktopEngineStartOutcome> =
        startStandaloneByeDpi(
            capabilities = ByeDpiDesktopCapabilities(true, true, true, "offline"),
            settings = DesktopByeDpiSettings(),
            bypassLan = false,
            connectRuntime = { id, _, _, _ ->
                events += id
                DesktopVpnController.State.ACTIVE_UNVERIFIED
            },
            startupCleanupComplete = { true },
            failure = { null },
        ).thenApply { started ->
            assertEquals(DesktopEngineStartOutcome.Started, started)
            runBlocking {
                finalizeDesktopPolicyStart(
                    runtime = runtime,
                    expectedPolicyEngineId = DesktopEngineSessionVerifier.policyEngineIdForAttempt("BYEDPI"),
                    probe = DesktopPolicyProbe { error("Standalone ByeDPI must not run a policy probe") },
                    advance = { session, proof -> session == null && proof == null },
                    disconnect = { error("Unexpected cleanup") },
                    onActive = { proof ->
                        assertNull(proof)
                        events += "local"
                    },
                )
            }
        }

    @Test
    fun `probe sees applied policy and resolver even if saved settings change during startup`() = runBlocking {
        runtime().use { runtime ->
            val owner = start(runtime)
            val store = desktopPolicyTestStore()
            val original = store.load()
            store.save(original.copy(defaultAction = DesktopRoutingAction.BLOCK))
            val outcome = finish(runtime) { session ->
                assertSame(owner, session)
                assertEquals(original, session.policy)
                assertEquals("192.0.2.53", session.dnsServerAddress)
                assertEquals("singbox", session.engineId)
                success
            }
            assertEquals(DesktopEngineStartOutcome.Started, outcome)
            assertEquals(success, owner.probeResult)
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
        }
    }

    @Test
    fun `late results cannot mark or stop a later session of the same engine`() = runBlocking {
        runtime().use { runtime ->
            val old = start(runtime)
            assertTrue(runtime.disconnect().await())
            val current = start(runtime)
            assertNotSame(old, current)
            assertFalse(runtime.markVerified(old, success))
            assertFalse(runtime.disconnectSession(old).await())
            assertSame(current, runtime.currentPolicySession)
            assertNull(current.probeResult)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
            val failure = finish(runtime) { throw java.io.IOException("metadata offline") }
            assertEquals(DesktopEngineStartOutcome.Started, failure)
            assertTrue(current.probeResult is LinuxPolicyProbeResult.Unavailable)
        }
    }

    @Test
    fun `disconnect waits for cancelled probe cleanup before releasing the protected route`() = runBlocking {
        runtime().use { runtime ->
            start(runtime)
            val running = CompletableDeferred<Unit>()
            val stopping = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val pending = async {
                finish(runtime) {
                    try {
                        running.complete(Unit)
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            stopping.complete(Unit)
                            release.await()
                            events += "probe:closed"
                        }
                    }
                }
            }
            val stopped = try {
                withTimeout(5_000) { running.await() }
                runtime.disconnect().also {
                    withTimeout(5_000) { stopping.await() }
                    assertFalse(it.isDone)
                    assertFalse("routes:close" in events)
                }
            } finally {
                release.complete(Unit)
            }
            assertTrue(stopped.await())
            assertEquals(DesktopEngineStartOutcome.Cancelled, pending.await())
            assertTrue("probe:closed" in events)
            assertTrue(events.indexOf("probe:closed") < events.indexOf("routes:close"))
            assertFalse("active" in events)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `Auto retries an unreachable route only when its cleanup succeeds`(cleanupFailed: Boolean) = runBlocking {
        runtime().use { runtime ->
            start(runtime, failFirstClose = cleanupFailed)
            val outcome = finish(runtime) { LinuxPolicyProbeResult.Failed("Сбой DNS") }
            assertTrue(outcome is DesktopEngineStartOutcome.Failed)
            assertFalse("active" in events)
            val engines = mutableListOf<String>()
            DesktopAutoConnectCoordinator().use { coordinator ->
                val result = coordinator.connect(
                    priority = listOf("SINGBOX", "URNETWORK"),
                    eligible = { true },
                    allowFallback = true,
                    start = { engine ->
                        engines += engine
                        CompletableFuture.completedFuture(
                            if (engine == "SINGBOX") outcome else DesktopEngineStartOutcome.Started,
                        )
                    },
                ).get(5, TimeUnit.SECONDS)
                if (cleanupFailed) {
                    assertEquals(DesktopAutoConnectCoordinator.Result.Blocked("SINGBOX", "Сбой DNS"), result)
                    assertEquals(listOf("SINGBOX"), engines)
                } else {
                    assertEquals(DesktopAutoConnectCoordinator.Result.Connected("URNETWORK"), result)
                    assertEquals(listOf("SINGBOX", "URNETWORK"), engines)
                }
            }
        }
    }
}
