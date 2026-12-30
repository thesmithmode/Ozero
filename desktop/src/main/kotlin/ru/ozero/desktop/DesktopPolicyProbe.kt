package ru.ozero.desktop

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.future.await
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.engines.singbox.REALITY_VERIFICATION_FAILURE
import ru.ozero.desktop.engines.singbox.attachProbe
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.core.LinuxPolicyTunReadiness
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.WindowsTunnelProbe
import ru.ozero.desktop.vpn.windows.WindowsTunnelProbeEnvironment
import ru.ozero.desktop.vpn.windows.WindowsTunnelProbePath
import ru.ozero.desktop.vpn.windows.WindowsTunnelProbeTransport

internal fun interface DesktopPolicyProbe {
    suspend fun verify(session: PolicySession): LinuxPolicyProbeResult
}

internal val LocalDesktopPolicyProbe = staticCompositionLocalOf<DesktopPolicyProbe?> {
    desktopPolicyProbeFor(System.getProperty("os.name").orEmpty())
}

internal fun desktopPolicyProbeFor(
    operatingSystem: String,
    linux: () -> LinuxPolicyTunReadiness = ::LinuxPolicyTunReadiness,
    windows: (PolicySession) -> WindowsTunnelProbeEnvironment? = { session ->
        session.windowsLeaseVerifier?.let { verifyLease ->
            WindowsTunnelProbeTransport(
                WindowsTunnelProbePath(
                    verifyLease, RoutePlan.SINGBOX_WINDOWS_INTERFACE, listOf(session.dnsServerAddress),
                ),
                allowPolicyFakeIp = true,
            )
        }
    },
): DesktopPolicyProbe? = when {
    operatingSystem.startsWith("Linux", ignoreCase = true) -> DesktopPolicyProbe { session ->
        linux().verify(session.policy, session.engineId, session.dnsServerAddress)
    }
    operatingSystem.startsWith("Windows", ignoreCase = true) -> DesktopPolicyProbe { session ->
        val environment = windows(session)
        if (environment == null) {
            LinuxPolicyProbeResult.Unavailable("Не удалось подтвердить действующую аренду туннеля Windows.")
        } else {
            WindowsTunnelProbe(environment).verify(session.policy, session.engineId)
        }
    }
    else -> null
}

/** Log only a fixed category; probe output and physical addresses are never included. */
internal fun DesktopAppState.recordLinuxProbeReason(result: LinuxPolicyProbeResult?) {
    val reason = when (result) {
        is LinuxPolicyProbeResult.Failed -> result.reason
        is LinuxPolicyProbeResult.Unavailable -> result.reason
        is LinuxPolicyProbeResult.Verified, null -> null
    } ?: return
    try {
        recordDesktopEvent(DesktopLogStore.Level.WARN, "PolicyProbe", "linux_probe reason=${reason.code}")
    } catch (_: Exception) {
        // Diagnostics must not change probe or cleanup outcomes.
    }
}

private suspend fun DesktopPolicyRuntime.probeSession(
    session: PolicySession,
    probe: DesktopPolicyProbe,
): LinuxPolicyProbeResult = supervisorScope {
    val task = async(Dispatchers.IO, start = CoroutineStart.LAZY) { probe.verify(session) }
    if (!withContext(Dispatchers.IO) { attachProbe(session, task) }) {
        task.cancel()
        throw CancellationException("Policy session changed before verification")
    }
    task.await()
}

/** A missing Linux policy probe cannot establish internet readiness. */
internal fun linuxPolicyActivationResult(
    linux: Boolean,
    expectedPolicyEngineId: String?,
    result: LinuxPolicyProbeResult?,
): LinuxPolicyProbeResult? = if (linux && expectedPolicyEngineId != null && result == null) {
    LinuxPolicyProbeResult.Unavailable("Проверка доступа в интернет недоступна.")
} else {
    result
}

/** A live HEV session may start, but its process readiness is not internet evidence. */
internal fun desktopAcceptByeDpiSession(
    linux: Boolean,
    policyEngineId: String?,
    engineId: String?,
    state: DesktopVpnController.State,
    markVerified: () -> Boolean,
): Boolean = if (linux && policyEngineId == null) {
    engineId == "byedpi" && state == DesktopVpnController.State.ACTIVE_UNVERIFIED
} else {
    markVerified()
}

private fun PolicySession?.rejectedRealityWithoutTraffic(result: LinuxPolicyProbeResult?): Boolean {
    if (result == null || result is LinuxPolicyProbeResult.Verified) return false
    if (result is LinuxPolicyProbeResult.Unavailable &&
        result.kind == LinuxPolicyProbeResult.UnavailableKind.TUNNEL_TRAFFIC_CONFIRMED
    ) {
        return false
    }
    return this?.proof?.realityVerificationFailed?.invoke() == true
}

/** A policy ID identifies the engine, but only the captured session identifies this particular start. */
internal suspend fun finalizeDesktopPolicyStart(
    runtime: DesktopPolicyRuntime,
    expectedPolicyEngineId: String?,
    probe: DesktopPolicyProbe?,
    advance: (PolicySession?, LinuxPolicyProbeResult?) -> Boolean,
    disconnect: suspend (PolicySession?) -> Boolean,
    onActive: suspend (LinuxPolicyProbeResult?) -> Unit,
    retryEndpointFailures: Boolean = false,
    onProbeResult: (LinuxPolicyProbeResult?) -> Unit = {},
): DesktopEngineStartOutcome {
    val session = runtime.currentPolicySession
    if (expectedPolicyEngineId != null && !expectedPolicyEngineId.equals(session?.engineId, ignoreCase = true)) {
        return DesktopEngineStartOutcome.Cancelled
    }
    val result = if (session != null && expectedPolicyEngineId != null && probe != null) {
        try {
            runtime.probeSession(session, probe)
        } catch (_: CancellationException) {
            return cancelledPolicyProbeOutcome(runtime, session, disconnect)
        } catch (_: Exception) {
            LinuxPolicyProbeResult.Unavailable("Не удалось проверить доступ в интернет.")
        }
    } else {
        null
    }
    onProbeResult(result)
    if (runtime.currentPolicySession !== session) return DesktopEngineStartOutcome.Cancelled
    if (session.rejectedRealityWithoutTraffic(result)) {
        return DesktopEngineStartOutcome.Failed(
            disconnect(session),
            REALITY_VERIFICATION_FAILURE,
            errorCode = "EGRESS_UNREACHABLE",
        )
    }
    val failureMessage = when (result) {
        is LinuxPolicyProbeResult.Failed -> result.message
        is LinuxPolicyProbeResult.Unavailable -> result.message.takeIf {
            retryEndpointFailures && result.kind == LinuxPolicyProbeResult.UnavailableKind.PROBE_ENDPOINTS_UNREACHABLE
        }
        else -> null
    }
    if (failureMessage != null) {
        return DesktopEngineStartOutcome.Failed(disconnect(session), failureMessage, errorCode = "EGRESS_UNREACHABLE")
    }
    return finalizeDesktopEngineStart(
        startedOutcome = DesktopEngineStartOutcome.Started,
        advanceActiveSession = { advance(session, result) },
        disconnectSessions = { runtime.currentPolicySession === session && disconnect(session) },
        onSessionActive = { onActive(session?.probeResult ?: result) },
    )
}

private suspend fun cancelledPolicyProbeOutcome(
    runtime: DesktopPolicyRuntime,
    session: PolicySession,
    disconnect: suspend (PolicySession?) -> Boolean,
): DesktopEngineStartOutcome {
    val cleaned = withContext(NonCancellable) {
        runtime.currentPolicySession !== session || disconnect(session)
    }
    return if (cleaned) {
        DesktopEngineStartOutcome.Cancelled
    } else {
        DesktopEngineStartOutcome.Failed(false, "Не удалось отключить маршрут после отмены проверки.")
    }
}

internal suspend fun disconnectDesktopStartupOwner(
    runtime: DesktopPolicyRuntime,
    session: PolicySession?,
    engineId: String,
    expectedPolicyEngineId: String?,
    engineSwitch: DesktopEngineSwitch,
    owners: Map<String, DesktopEngineSwitch.Session>,
    onOwnedCleanupComplete: () -> Unit = {},
): Boolean = withContext(NonCancellable + Dispatchers.IO) {
    DesktopEngineSessionVerifier.disconnectIfCurrentOwner(
        attemptedEngineId = engineId,
        activePolicyEngineId = runtime.snapshot().engineId,
        expectedPolicyEngineId = expectedPolicyEngineId,
    ) {
        val policyStopped = session == null ||
            withTimeoutOrNull(30_000) {
                runtime.disconnectSession(session).await()
            } == true
        if (!policyStopped) return@disconnectIfCurrentOwner false
        val owner = when (engineId) {
            "WARP", "FPTN", "URNETWORK" -> engineId
            "BYEDPI" -> engineId.takeIf { expectedPolicyEngineId == null }
            else -> null
        }
        val stopped = owner == null || engineSwitch.disconnectSessions(listOf(owners.getValue(owner)))
        // disconnectSession checks the captured session under the runtime lock. A skipped
        // owner or failed stop cannot establish that this startup was cleaned up.
        if (stopped && session != null && runtime.currentPolicySession == null) onOwnedCleanupComplete()
        stopped
    }
}
