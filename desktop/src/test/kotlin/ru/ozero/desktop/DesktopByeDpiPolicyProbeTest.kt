package ru.ozero.desktop

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeTestTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTarget
import ru.ozero.desktop.engines.singbox.desktopPolicyRuntimeFakeRunner
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

@EnabledOnOs(OS.LINUX)
internal class DesktopByeDpiPolicyProbeTest : MainOrchestrationFixture() {
    @Test
    fun `a missing Linux policy probe remains unavailable`() {
        val result = linuxPolicyActivationResult(true, "byedpi", null)
        assertTrue(result is LinuxPolicyProbeResult.Unavailable)
        assertEquals(null, linuxPolicyActivationResult(false, "byedpi", null))
        assertEquals(null, linuxPolicyActivationResult(true, null, null))
    }

    @Test
    fun `ByeDPI probe distinguishes verified traffic unavailable checks and Auto failures`() = runBlocking {
        val verified = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))
        val unavailable = LinuxPolicyProbeResult.Unavailable("unavailable")
        val endpoints = LinuxPolicyProbeResult.Unavailable(
            "unreachable", LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE,
        )
        for (result in listOf(verified, unavailable, endpoints, LinuxPolicyProbeResult.Failed("route failed"))) {
            val events = mutableListOf<String>()
            DesktopPolicyRuntime(desktopPolicyTestStore()) {
                desktopPolicyRuntimeFakeRunner(home.resolve("byedpi-proof"), events)
            }.use { runtime ->
                val base = DesktopPolicyRuntimeTestTarget("byedpi", 24001, events)
                val target = object : PolicyTunTarget by base {
                    override val upstreamHosts = emptyList<String>()
                    override val linuxByeDpiLeaseId = "11111111-1111-4111-8111-111111111111"
                }
                assertEquals(
                    DesktopProxyConnection.StartOutcome.Started,
                    runtime.startTargets(listOf(target), false).get(5, TimeUnit.SECONDS),
                )
                val session = checkNotNull(runtime.currentPolicySession)
                val outcome = finalizeDesktopPolicyStart(
                    runtime = runtime,
                    expectedPolicyEngineId = "byedpi",
                    probe = DesktopPolicyProbe { result },
                    advance = { current, proof -> runtime.markVerified(current, proof) },
                    disconnect = { current -> runtime.disconnectSession(current).await() },
                    onActive = {},
                    retryEndpointFailures = true,
                )
                when (result) {
                    verified -> {
                        assertEquals(DesktopEngineStartOutcome.Started, outcome)
                        assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
                        assertTrue(runtime.ownsVerifiedEvidence(session, "byedpi", verified))
                    }
                    unavailable -> {
                        assertEquals(DesktopEngineStartOutcome.Started, outcome)
                        assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
                        assertFalse(runtime.ownsVerifiedEvidence(session, "byedpi", verified))
                    }
                    else -> {
                        assertTrue(outcome is DesktopEngineStartOutcome.Failed && outcome.cleanupComplete)
                        assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
                        assertFalse(runtime.ownsVerifiedEvidence(session, "byedpi", verified))
                    }
                }
            }
        }
    }
}
