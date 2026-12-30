package ru.ozero.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.desktop.engines.singbox.AutoPolicyLoss
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.desktopIdentityBoundHandoverSupported
import ru.ozero.desktop.vpn.core.finishKaringHandover
import ru.ozero.desktop.vpn.core.startWithKaringHandover

internal class DesktopVpnStartup(
    val attempt: DesktopStartAttempt,
    val metadataRequestGeneration: Long,
    val expectedPolicyEngineId: String?,
    val systemVpn: Boolean,
) {
    var registrationRequired = false
    var routesBeforeRegistration: Set<DesktopVpnRouteOwner>? = null
    var warpProfile: DesktopWarpProfileSlot? = null
}

internal suspend fun DesktopAppState.beginDesktopVpnStartup(
    attempt: DesktopStartAttempt,
): DesktopEngineStartOutcome = with(attempt) {
    val metadataRequestGeneration = if (selection.resumed) {
        cancelDesktopIpMetadataLookup()
        desktopIpMetadataRequestGeneration.get()
    } else {
        initialMetadataGeneration
    }
    connectProgress = progress
    progressOwner.set(cancellation to progress)
    val expectedPolicyEngineId = desktopPolicyEngineIdForAttempt(engineId)
    progress.evidence.policyEngine(expectedPolicyEngineId)
    val systemVpn = requiresDesktopSystemVpn(
        engineId,
        expectedPolicyEngineId,
        System.getProperty("os.name").startsWith("Linux", ignoreCase = true),
        byeDpiCapabilities.availableForFullTunnel,
        windowsStandaloneWarp = engineId == DesktopEngineOption.WARP.name &&
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true) &&
            isWindowsStandaloneWarpConfig(routingEditor.config),
    )
    val startup = DesktopVpnStartup(attempt, metadataRequestGeneration, expectedPolicyEngineId, systemVpn)
    if (engineId == DesktopEngineOption.WARP.name) prepareStartupWarp(startup)?.let { return@with it }
    if (cancellation.isCancelled) return@with DesktopEngineStartOutcome.Cancelled
    try {
        startWithObservedRoutes(startup)
    } finally {
        progress.evidence.karingRestore(finishKaringHandover(karingHandover))
    }
}

internal suspend fun DesktopAppState.observeStartupRoutes(attempt: DesktopStartAttempt): Set<DesktopVpnRouteOwner>? {
    attempt.progress.advance(DesktopConnectPhase.ROUTES)
    val observed = withTimeoutOrNull(3_000) {
        runInterruptible(Dispatchers.IO) { takeoverRouteSnapshot() }
    }
    attempt.initialRoute.set(observed)
    return observed
}

private suspend fun DesktopAppState.checkRecoveryRoute(
    attempt: DesktopStartAttempt,
    observed: Set<DesktopVpnRouteOwner>?,
): DesktopEngineStartOutcome? {
    val appState = this
    val recovery = attempt.selection.recovery
    if (recovery != null) {
        if (observed?.isEmpty() != true) return handoverRouteChanged(attempt.selection.autoPriority)
        val eligible = withContext(Dispatchers.IO) {
            recovery.eligibleOnCurrentNetwork(appState)
        }
        if (!eligible || !recovery.current(appState) || attempt.cancellation.isCancelled) {
            return DesktopEngineStartOutcome.Cancelled
        }
        if (recovery.loss == AutoPolicyLoss.EGRESS_UNREACHABLE) {
            recovery.previous.history.record(
                recovery.previous.owner.engineId,
                DesktopEngineStartOutcome.Failed(true, "Нет доступа в интернет.", "EGRESS_UNREACHABLE"),
            )
        }
    } else if (observed?.isEmpty() != true || attempt.consentHandover) {
        attempt.cancellation.protectedAutoStart = null
    }
    return null
}

private suspend fun DesktopAppState.startWithObservedRoutes(
    startup: DesktopVpnStartup,
): DesktopEngineStartOutcome = with(startup.attempt) {
    // Capture before handover so a VPN arriving during handover cannot become baseline.
    val observed = if (startup.systemVpn) observeStartupRoutes(startup.attempt) else null
    var takeoverRoutes = if (startup.systemVpn) desktopTakeoverBaseline(observed) else emptySet()
    checkRecoveryRoute(startup.attempt, observed)?.let { return@with it }
    val linux = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
    val grant = desktopStartupConsent(
        confirmedOriginalRoute, observed, consentHandover, selection.allowVerifiedKaring,
        startup.registrationRequired, startup.routesBeforeRegistration, startup.systemVpn, linux,
        desktopIdentityBoundHandoverSupported(engineId),
    ) ?: return@with handoverRouteChanged(selection.autoPriority)
    if (grant.validateSetup) {
        karingStartupSetupFailure(engineId)?.let { return@with DesktopEngineStartOutcome.Failed(true, it) }
    }
    var karingReleased = false
    var operaGateFailure: DesktopEngineStartOutcome.Failed? = null
    val started = startWithKaringHandover(
        grant.karing,
        systemVpn = startup.systemVpn,
        engineId = engineId,
        handover = karingHandover,
        expectedRoute = grant.expectedRoute,
        onHandoverReleased = {
            karingReleased = true
            progress.evidence.karingReleased(linux)
            grant.releasedRoute?.let { takeoverRoutes = takeoverRoutes - it.copy(handoverManager = null) }
        },
        isCancelled = { cancellation.isCancelled },
        validateBeforeHandover = {
            operaInputFailure(startup)?.also { operaGateFailure = it }?.message ?: validateStartupInputs(startup)
        },
        prepareBeforeHandover = if (engineId == DesktopEngineOption.GFVPN.name && selection.autoPriority == null) {
            { prepareGfVpnHandoverRefresh(cancellation) }
        } else {
            null
        },
        onRestoreResult = progress.evidence::karingRestore,
    ) {
        // A grant consumed by Karing cannot be reused by the helper.
        launchStartupEngine(startup, grant.helper && !karingReleased, grant.linuxIdentity)
    }
    if (started != DesktopEngineStartOutcome.Started) {
        return@with operaGateResult(started, operaGateFailure)
    }
    verifyDesktopStartup(startup, takeoverRoutes, grant.helper && !karingReleased, linux, karingReleased)
}

private fun operaGateResult(
    outcome: DesktopEngineStartOutcome,
    failure: DesktopEngineStartOutcome.Failed?,
): DesktopEngineStartOutcome = if (failure != null && outcome is DesktopEngineStartOutcome.Failed) {
    outcome.copy(reason = failure.reason)
} else {
    outcome
}

private fun DesktopAppState.operaInputFailure(startup: DesktopVpnStartup): DesktopEngineStartOutcome.Failed? {
    val guard = startup.attempt.operaGuard ?: return null
    if (!operaAttemptChanged(guard)) return null
    return DesktopEngineStartOutcome.Failed(
        true, OPERA_ATTEMPT_CHANGED, reason = DesktopEngineStartOutcome.FailureReason.INPUT_CHANGED,
    )
}

private fun DesktopAppState.validateStartupInputs(startup: DesktopVpnStartup): String? = with(startup.attempt) {
    when {
        engineId == DesktopEngineOption.GFVPN.name && gfVpnAttemptInputsChanged(cancellation) ->
            "Настройки gfVPN изменились. Повторите подключение."
        else -> karingStartupSetupFailure(engineId)
            ?: startup.expectedPolicyEngineId?.let { karingPolicySetupFailure(it) }
    }
}

private suspend fun DesktopAppState.launchStartupEngine(
    startup: DesktopVpnStartup,
    helperConsent: Boolean,
    linuxHandoverIdentity: DesktopVpnRouteOwner?,
): DesktopEngineStartOutcome = with(startup.attempt) {
    if (!cancellation.isCancelled && singboxAutomaticSelected && hasSingboxPolicy(engineId)) {
        cancellation.singboxCandidateOrder = singboxCandidateMemory.orderForStart()
    }
    val stale = selection.recovery != null && (!selection.current() || !canStartUnderAutoGuard(engineId))
    val operaFailure = if (!cancellation.isCancelled && !stale) operaInputFailure(startup) else null
    val start = if (cancellation.isCancelled || stale) {
        cancellation.confirmCancelledStartupCleanup()
        null
    } else if (operaFailure != null) {
        java.util.concurrent.CompletableFuture.completedFuture(operaFailure)
    } else {
        progress.advance(DesktopConnectPhase.STARTING)
        startIdleDesktopEngineAttempt(
            engineId, helperConsent, startup.warpProfile, cancellation, linuxHandoverIdentity,
            operaInputs = operaGuard?.inputs,
        )
    }
    if (start != null && cancellation.isCancelled) cancelDesktopEngineOwner(engineId)
    start?.await() ?: DesktopEngineStartOutcome.Cancelled
}

private fun DesktopAppState.hasSingboxPolicy(engineId: String): Boolean =
    requiredPolicyEngineIds(engineId.lowercase()).any { it == "singbox" || it == "byedpi-singbox" }
