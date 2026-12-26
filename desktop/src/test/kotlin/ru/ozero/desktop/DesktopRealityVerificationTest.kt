package ru.ozero.desktop

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetProxy
import ru.ozero.desktop.engines.singbox.REALITY_VERIFICATION_FAILURE
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.engines.singbox.drainSingboxOutput
import ru.ozero.desktop.engines.singbox.isSingboxRealityRejection
import ru.ozero.desktop.engines.singbox.policyRevisionProof
import ru.ozero.desktop.engines.singbox.singboxConfigWithPrivateLogging
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyChainEngine
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.core.ProxyEngineSession

@Timeout(30)
internal class DesktopRealityVerificationTest : MainOrchestrationFixture() {
    private val events = CopyOnWriteArrayList<String>()
    private val errorLine = "ERROR connection to secret.example:443 using outbound/vless[proxy]: " +
        "reality verification failed"
    private val unavailable = LinuxPolicyProbeResult.Unavailable("No response")
    private fun runtime() = DesktopPolicyRuntime(desktopPolicyTestStore()) {
        desktopPolicyRuntimeFakeRunner(home.resolve("policy"), events)
    }

    private fun target(rejected: AtomicBoolean): PolicyTunTargetProxy {
        val engine = object : DesktopProxyEngine {
            override val id = "singbox"
            override fun start(configJson: String) = ProxyEngineSession(
                host = "127.0.0.1",
                port = 24001,
                realityVerificationFailed = rejected::get,
            ) { events += "close proxy" }
        }
        return PolicyTunTargetProxy.start(engine, "{}", listOf("192.0.2.7"))
    }

    private fun start(runtime: DesktopPolicyRuntime, rejected: AtomicBoolean): DesktopPolicyRuntime.PolicySession {
        val started = runtime.startTargets(
            listOf(target(rejected)),
            bypassLan = false,
            dnsServerAddress = "192.0.2.53",
        ).get(5, TimeUnit.SECONDS)
        assertEquals(DesktopProxyConnection.StartOutcome.Started, started)
        return checkNotNull(runtime.currentPolicySession)
    }

    private suspend fun finish(
        runtime: DesktopPolicyRuntime,
        engineId: String = "singbox",
        probe: DesktopPolicyProbe,
    ) =
        finalizeDesktopPolicyStart(
            runtime = runtime,
            expectedPolicyEngineId = engineId,
            probe = probe,
            advance = { session, result -> runtime.markVerified(session, result) },
            disconnect = { session -> runtime.disconnectSession(checkNotNull(session)).await() },
            onActive = { events += "active" },
        )

    @Test
    fun manualStartRollsBackOnCurrentRealityFailureButNotOnPreviousOutput() = runBlocking {
        runtime().use { runtime ->
            val first = AtomicBoolean()
            start(runtime, first)
            val failed = finish(runtime) {
                first.set(isSingboxRealityRejection(errorLine))
                unavailable
            } as DesktopEngineStartOutcome.Failed
            assertEquals("EGRESS_UNREACHABLE", failed.errorCode)
            assertTrue(failed.cleanupComplete)
            assertEquals(REALITY_VERIFICATION_FAILURE, failed.message)
            assertEquals(failed.message, DesktopConnectionDiagnostics.sanitizeMessage(failed.message, "fallback"))
            assertNull(runtime.currentPolicySession)
            assertFalse("active" in events)
            assertEquals(1, events.count { it == "routes:close" })
            assertEquals(1, events.count { it == "close proxy" })
            val current = start(runtime, AtomicBoolean())
            assertEquals(DesktopEngineStartOutcome.Started, finish(runtime) { unavailable })
            assertSame(current, runtime.currentPolicySession)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
        }
    }

    private fun chainTarget(rejected: AtomicBoolean): PolicyTunTargetProxy {
        val head = object : DesktopProxyEngine {
            override val id = "byedpi"
            override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 24000) {
                events += "close head"
            }
        }
        val tail = object : DesktopProxyEngine {
            override val id = "singbox"
            override fun start(configJson: String) = ProxyEngineSession(
                "127.0.0.1", 24001, realityVerificationFailed = rejected::get,
            ) { events += "close tail" }
        }
        val chain = DesktopProxyChainEngine(
            head, tail, "{}", """{"outbounds":[{"type":"vless","server":"example.com"}]}""",
        )
        return PolicyTunTargetProxy.start(chain, "{}", listOf("192.0.2.7"), "byedpi-singbox")
    }

    @Test
    fun chainRealityFailureRollsBackOnlyForTheOwningPrimaryTarget() = runBlocking {
        val proxy = chainTarget(AtomicBoolean(true))
        assertTrue(checkNotNull(policyRevisionProof(listOf(proxy), "byedpi-singbox").realityVerificationFailed)())
        assertNull(policyRevisionProof(listOf(proxy), "singbox").realityVerificationFailed)
        assertNull(policyRevisionProof(listOf(proxy), "BYEDPI-SINGBOX").realityVerificationFailed)
        target(AtomicBoolean(false)).use { single ->
            assertFalse(checkNotNull(policyRevisionProof(listOf(single, proxy), "singbox").realityVerificationFailed)())
            assertNull(policyRevisionProof(listOf(single, proxy), "byedpi-singbox").realityVerificationFailed)
            assertNull(policyRevisionProof(listOf(proxy, single), "singbox").realityVerificationFailed)
        }
        runtime().use { runtime ->
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                runtime.startTargets(listOf(proxy), bypassLan = false, dnsServerAddress = "192.0.2.53")
                    .get(5, TimeUnit.SECONDS),
            )
            val failed = finish(runtime, "byedpi-singbox") { unavailable } as DesktopEngineStartOutcome.Failed
            assertEquals("EGRESS_UNREACHABLE", failed.errorCode)
            assertEquals(REALITY_VERIFICATION_FAILURE, failed.message)
            assertTrue(failed.cleanupComplete)
            assertNull(runtime.currentPolicySession)
            assertFalse("active" in events)
            assertEquals(1, events.count { it == "routes:close" })
            assertEquals(1, events.count { it == "close tail" })
            assertEquals(1, events.count { it == "close head" })
        }
    }

    @Test
    fun cancellingChainVerificationCleansUpInsteadOfReportingRealityFailure() = runBlocking {
        val proxy = chainTarget(AtomicBoolean(true))
        runtime().use { runtime ->
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                runtime.startTargets(listOf(proxy), bypassLan = false, dnsServerAddress = "192.0.2.53")
                    .get(5, TimeUnit.SECONDS),
            )
            assertEquals(
                DesktopEngineStartOutcome.Cancelled,
                finish(runtime, "byedpi-singbox") { throw java.util.concurrent.CancellationException() },
            )
            assertNull(runtime.currentPolicySession)
            assertFalse("active" in events)
            assertEquals(1, events.count { it == "routes:close" })
            assertEquals(1, events.count { it == "close tail" })
            assertEquals(1, events.count { it == "close head" })
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun observedTrafficOutweighsAnIndividualRejectedConnection(verified: Boolean) = runBlocking {
        runtime().use { runtime ->
            val session = start(runtime, AtomicBoolean(true))
            val proof = if (verified) {
                LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.3", null, null, null))
            } else {
                LinuxPolicyProbeResult.Unavailable(
                    "Bound traffic confirmed",
                    LinuxPolicyProbeResult.UnavailableKind.TUNNEL_TRAFFIC_CONFIRMED,
                )
            }
            assertEquals(DesktopEngineStartOutcome.Started, finish(runtime) { proof })
            assertSame(session, runtime.currentPolicySession)
            assertEquals(proof, session.probeResult)
            assertTrue("active" in events)
        }
    }

    @Test
    fun importedFileLoggingCannotBypassThePrivateOutputPipe() {
        val source = """{"log":{"output":"secret.log","level":"trace","disabled":true},"outbounds":[]}"""
        val runtime = JSONObject(singboxConfigWithPrivateLogging(source))
        assertEquals(setOf("level"), runtime.getJSONObject("log").keySet())
        assertEquals("warn", runtime.getJSONObject("log").getString("level"))
        assertEquals(0, runtime.getJSONArray("outbounds").length())
        assertThrows(IllegalArgumentException::class.java) {
            singboxConfigWithPrivateLogging(source.replace("log", "LOG"))
        }
    }

    @Test
    fun onlyPrimarySingboxEvidenceCountsAndLogsContainNoRawNativeOutput() {
        target(AtomicBoolean(true)).use { proxy ->
            assertNull(policyRevisionProof(listOf(proxy), "warp").realityVerificationFailed)
        }
        val benign = listOf(
            "ERROR outbound/vless[proxy]: context canceled",
            "ERROR outbound/vless[proxy]: i/o timeout",
            "ERROR outbound/vless[proxy]: TLS handshake failed",
            "ERROR outbound/socks[other]: reality verification failed",
            "INFO outbound/vless[proxy]: reality verification failed.example",
        )
        assertTrue(benign.none(::isSingboxRealityRejection))
        val colored = "\u001b[31m$errorLine\u001b[0m"
        val lines = benign + listOf(colored, errorLine, "x".repeat(3000) + errorLine)
        val logged = mutableListOf<String>()
        var rejected = 0
        val reader = drainSingboxOutput(
            input = lines.joinToString("\n").byteInputStream(),
            onLine = { if (isSingboxRealityRejection(it)) rejected++ },
            record = { logged += it },
        )
        reader.join(2_000)
        assertFalse(reader.isAlive)
        assertEquals(2, rejected)
        assertEquals(1, logged.count { it == REALITY_VERIFICATION_FAILURE })
        assertTrue(logged.none { "secret" in it || "proxy" in it || "443" in it })
    }
}
