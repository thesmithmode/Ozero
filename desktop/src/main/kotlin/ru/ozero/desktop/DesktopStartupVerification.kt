package ru.ozero.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

internal suspend fun DesktopAppState.verifyDesktopStartup(
    startup: DesktopVpnStartup,
    takeoverRoutes: Set<DesktopVpnRouteOwner>,
    helperConsent: Boolean,
    linuxRouteHandover: Boolean,
    karingReleased: Boolean,
): DesktopEngineStartOutcome = with(startup.attempt) {
    val expectedPolicyEngineId = startup.expectedPolicyEngineId
    if (!cancellation.beginVerification()) return@with disconnectCancelledStartup(startup)
    progress.advance(DesktopConnectPhase.VERIFYING)
    if (startup.systemVpn) {
        publishStartupBaseline(
            engineId, expectedPolicyEngineId, desktopTakeoverBaselineAfterStart(takeoverRoutes, helperConsent),
        )
    }
    val verificationSession = policyRuntime.currentPolicySession
    var verificationResult: LinuxPolicyProbeResult? = null
    val finalized = finalizeDesktopPolicyStart(
        runtime = policyRuntime,
        expectedPolicyEngineId = expectedPolicyEngineId,
        probe = policyProbe,
        // A manual handover must not strand the user after Karing was confirmed gone.
        retryEndpointFailures = selection.autoPriority != null || (linuxRouteHandover && karingReleased),
        onProbeResult = {
            verificationResult = it
            recordLinuxProbeReason(it)
        },
        advance = { session, result ->
            advanceStartup(engineId, expectedPolicyEngineId, linuxRouteHandover, session, result)
        },
        disconnect = { session ->
            disconnectDesktopStartupOwner(
                policyRuntime, session, engineId, expectedPolicyEngineId, engineSwitch, switchSessionsByOwner,
            )
        },
        onActive = { result ->
            val effectiveResult = startupProbeResult(startup, result)
            if (expectedPolicyEngineId == null) verificationResult = effectiveResult
            if (effectiveResult != null || expectedPolicyEngineId == null) {
                recordStartupProbe(engineId, startup.systemVpn, effectiveResult)
            } else {
                requestStartupIp(engineId, cancellation, startup.metadataRequestGeneration)
            }
        },
    )
    if (finalized !is DesktopEngineStartOutcome.Started) {
        progress.evidence.internetResult(linuxRouteHandover, expectedPolicyEngineId, false, verificationResult)
        recordVerificationFailure(engineId, finalized)
        return@with finalized
    }
    if (!cancellation.commit()) return@with disconnectCancelledStartup(startup)
    val ownsVerifiedEvidence = policyRuntime.ownsVerifiedEvidence(
        verificationSession, expectedPolicyEngineId, verificationResult,
    )
    if (ownsVerifiedEvidence ||
        (expectedPolicyEngineId == null && verificationResult is LinuxPolicyProbeResult.Verified)
    ) {
        selection.verified.set(cancellation to verificationSession)
    }
    progress.evidence.internetResult(
        linux = linuxRouteHandover,
        expectedPolicyEngineId = expectedPolicyEngineId,
        ownsVerifiedEvidence = ownsVerifiedEvidence,
        result = verificationResult,
    )
    finalized
}

private suspend fun DesktopAppState.disconnectCancelledStartup(startup: DesktopVpnStartup): DesktopEngineStartOutcome {
    val cleaned = disconnectDesktopStartupOwner(
        policyRuntime, policyRuntime.currentPolicySession, startup.attempt.engineId,
        startup.expectedPolicyEngineId, engineSwitch, switchSessionsByOwner,
    )
    return if (cleaned) {
        DesktopEngineStartOutcome.Cancelled
    } else {
        DesktopEngineStartOutcome.Failed(false, "Не удалось очистить отменённое подключение.")
    }
}

private fun DesktopAppState.publishStartupBaseline(
    engineId: String,
    expectedPolicyEngineId: String?,
    takeoverRoutes: Set<DesktopVpnRouteOwner>,
) {
    val session = if (expectedPolicyEngineId != null) policyRuntime.currentPolicySession else null
    val owner = session?.let { "policy:${it.engineId}" }
        ?: "byedpi".takeIf { engineId == DesktopEngineOption.BYEDPI.name }
        ?: "warp".takeIf {
            engineId == DesktopEngineOption.WARP.name && expectedPolicyEngineId == null
        }
    if (owner != null) {
        val warpGeneration = if (owner == "warp") {
            warpConnection.activeNetworkGuardGeneration()
        } else {
            null
        }
        takeoverBaseline.value = DesktopTakeoverBaseline(
            owner, session, takeoverRoutes, warpGeneration,
        )
    }
}

private fun DesktopAppState.advanceStartup(
    engineId: String,
    expectedPolicyEngineId: String?,
    linuxRouteHandover: Boolean,
    session: PolicySession?,
    result: LinuxPolicyProbeResult?,
): Boolean {
    return if (engineId == DesktopEngineOption.WARP.name && expectedPolicyEngineId == null) {
        val snapshot = warpConnection.snapshot()
        snapshot.sessionPresent &&
            !snapshot.operationPending &&
            snapshot.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED
    } else {
        DesktopEngineSessionVerifier.markVerified(
            attemptedEngineId = engineId,
            activePolicyEngineId = policyRuntime.snapshot().engineId,
            expectedPolicyEngineId = expectedPolicyEngineId,
            markPolicyRuntime = {
                policyRuntime.markVerified(
                    session,
                    linuxPolicyActivationResult(
                        linuxRouteHandover, expectedPolicyEngineId, result,
                    ),
                )
            },
            markWarp = warpConnection::markVerified,
            markFptn = fptnConnection::markVerified,
            markByeDpi = {
                desktopAcceptByeDpiSession(
                    linuxRouteHandover, expectedPolicyEngineId, byeDpiRuntime.selectedEngineId,
                    byeDpiRuntime.state, byeDpiRuntime::markVerified,
                )
            },
            markUrNetwork = urNetworkConnection::markVerified,
        )
    }
}

private suspend fun DesktopAppState.startupProbeResult(
    startup: DesktopVpnStartup,
    result: LinuxPolicyProbeResult?,
): LinuxPolicyProbeResult? {
    val standaloneWindowsWarp = startup.attempt.engineId == DesktopEngineOption.WARP.name &&
        startup.expectedPolicyEngineId == null &&
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    if (!standaloneWindowsWarp) return result
    return verifyStandaloneWindowsWarp(startup.attempt.cancellation, startup.metadataRequestGeneration) ?: result
}

private fun DesktopAppState.recordStartupProbe(
    engineId: String,
    systemVpn: Boolean,
    effectiveResult: LinuxPolicyProbeResult?,
) {
    recordDesktopEvent(
        if (effectiveResult is LinuxPolicyProbeResult.Unavailable) {
            DesktopLogStore.Level.WARN
        } else {
            DesktopLogStore.Level.INFO
        },
        engineId,
        when (effectiveResult) {
            is LinuxPolicyProbeResult.Verified -> "Доступ в интернет проверен."
            is LinuxPolicyProbeResult.Unavailable -> DesktopLogStore.sanitizeNetworkOutput(effectiveResult.message)
            else -> if (engineId == DesktopEngineOption.WARP.name) {
                "WARP подключён; доступ в интернет пока не проверен."
            } else if (engineId == DesktopEngineOption.BYEDPI.name && systemVpn) {
                "ByeDPI подключён; доступ в интернет пока не проверен."
            } else {
                "Локальный режим ByeDPI без внешнего VPN."
            }
        },
    )
}

private suspend fun DesktopAppState.recordVerificationFailure(engineId: String, finalized: DesktopEngineStartOutcome) {
    if (finalized == DesktopEngineStartOutcome.Cancelled) return
    if (finalized is DesktopEngineStartOutcome.Failed && finalized.errorCode == "EGRESS_UNREACHABLE") {
        recordDesktopEvent(
            DesktopLogStore.Level.WARN, engineId, DesktopLogStore.sanitizeNetworkOutput(finalized.message),
        )
        return
    }
    val failure =
        IllegalStateException("The active VPN session changed before startup was finalized")
    withContext(Dispatchers.IO) {
        runCatching {
            desktopLogStore.appendFailure(
                "Connection",
                "Active VPN session verification failed",
                failure,
            )
        }
    }
    withContext(Dispatchers.Main) { desktopConnectionIpMetadata = null }
}
