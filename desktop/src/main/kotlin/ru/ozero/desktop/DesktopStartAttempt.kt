package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.future.future
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal class DesktopSelection(
    val autoPriority: List<String>? = null,
    val resumed: Boolean = false,
    val retryGuard: DesktopEngineSwitch.RetryGuard? = null,
    val operaGuard: OperaAttemptGuard? = null,
    val allowVerifiedKaring: Boolean = false,
    val current: () -> Boolean = { true },
    val recovery: DesktopAutoRecovery? = null,
) {
    val verified = AtomicReference<Pair<DesktopEngineSwitch.Cancellation, PolicySession?>?>()
}

internal class DesktopStartAttempt(
    val progress: DesktopConnectProgress,
    val engineId: String,
    val consentHandover: Boolean,
    val confirmedOriginalRoute: DesktopVpnRouteOwner?,
    val selection: DesktopSelection,
    val operaGuard: OperaAttemptGuard?,
    val cancellation: DesktopEngineSwitch.Cancellation,
    val warpCancellation: AtomicBoolean?,
    val initialMetadataGeneration: Long,
) {
    val initialRoute = AtomicReference<Set<DesktopVpnRouteOwner>?>(null)
}

internal val DesktopAppState.startDesktopEngineAttempt: DesktopEngineAttemptStarter get() = { id, consent ->
    startRegisteredDesktopAttempt(id, consent, null, DesktopSelection()) { }
}

internal fun DesktopAppState.startRegisteredDesktopAttempt(
    engineId: String,
    consent: Boolean,
    route: DesktopVpnRouteOwner?,
    selection: DesktopSelection,
    registered: (DesktopEngineSwitch.Cancellation) -> Unit,
): CompletableFuture<DesktopEngineStartOutcome> {
    val progress = DesktopConnectProgress(engineId, recordDesktopEvent, recordDesktopFailure)
    return progress.trace {
        prepareDesktopAttempt(progress, engineId, consent, route, selection, registered)
    }
}

internal fun DesktopAppState.preflightDesktopAttempt(
    engineId: String,
    consentHandover: Boolean,
    confirmedOriginalRoute: DesktopVpnRouteOwner?,
    selection: DesktopSelection,
): CompletableFuture<DesktopEngineStartOutcome>? {
    if (desktopProbeBlocksConnection) return failedBeforeStart(desktopProbeBusyMessage)
    if (desktopBackupRestoring) {
        return CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
    }
    if (consentHandover && requiresManualPolicyHandover(engineId, confirmedOriginalRoute)) {
        return failedBeforeStart(
            "Правила маршрутизации изменились. Отключите конфликтующий VPN вручную и повторите подключение.",
        )
    }
    if (engineId == DesktopEngineOption.WARP.name && !warpCatalogUsable()) {
        // Do not treat a failed catalogue read as first use and silently replace the user's profiles.
        return failedBeforeStart(WARP_CATALOG_RECOVERY)
    }
    if (engineId == DesktopEngineOption.SINGBOX.name &&
        !singboxAutomaticSelected &&
        manualSingboxProfileForStart?.isLocalProxy == true
    ) {
        if (selection.autoPriority != null) {
            return failedBeforeStart("Локальный прокси доступен только при ручном выборе sing-box.")
        }
        resolveConfiguredSingbox().exceptionOrNull()?.let { failure ->
            return failedBeforeStart(failure.publicStartupReason("Не удалось выбрать локальный прокси."))
        }
    }
    return null
}

private fun DesktopAppState.prepareDesktopAttempt(
    progress: DesktopConnectProgress,
    engineId: String,
    consentHandover: Boolean,
    confirmedOriginalRoute: DesktopVpnRouteOwner?,
    selection: DesktopSelection,
    onRegistered: (DesktopEngineSwitch.Cancellation) -> Unit,
): CompletableFuture<DesktopEngineStartOutcome> {
    preflightDesktopAttempt(engineId, consentHandover, confirmedOriginalRoute, selection)?.let { return it }
    val operaGuard = if (operaUsedByAttempt(engineId)) selection.operaGuard ?: captureOperaAttempt() else null
    val cancellation = engineSwitch.registerCancellation(engineId)
        ?: return CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
    val warpCancellation = AtomicBoolean(false).takeIf { engineId == DesktopEngineOption.WARP.name }
    if (warpCancellation != null && !warpFirstConnectCancellation.compareAndSet(null, warpCancellation)) {
        engineSwitch.releaseCancellation(cancellation)
        return CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
    }
    if (engineId == DesktopEngineOption.GFVPN.name) {
        gfVpnStartGeneration.incrementAndGet()
        gfVpnPreHandoverRefresh = null
        gfVpnStartInputs = gfVpnAttemptInputs()
        gfVpnStartOwner = cancellation
        gfVpnStartCancelling = false
    }
    if (operaGuard != null) {
        synchronized(operaAttemptLock) { operaAttemptInputsByOwner[cancellation] = operaGuard.inputs }
    }
    onRegistered(cancellation)
    val resumed = selection.resumed
    val autoPriority = selection.autoPriority
    // A dialog can outlive the session that raised it. Wait for admission before touching newer metadata.
    if (!resumed) {
        cancelDesktopIpMetadataLookup()
    }
    val initialMetadataGeneration = desktopIpMetadataRequestGeneration.get()
    val attempt = DesktopStartAttempt(
        progress, engineId, consentHandover, confirmedOriginalRoute, selection,
        operaGuard, cancellation, warpCancellation, initialMetadataGeneration,
    )
    return coroutineScope.future { runDesktopAttempt(attempt) }.whenComplete { _, _ ->
        releaseDesktopAttempt(attempt)
    }.whenComplete { result, _ ->
        val failedOutcome = result as? DesktopEngineStartOutcome.Failed
        if (failedOutcome != null && selection.recovery == null) {
            desktopObservedHandoverPrompt(engineId, failedOutcome, attempt.initialRoute.get(), autoPriority)?.let {
                queueDesktopHandoverPrompt(cancellation, it, selection.operaGuard ?: operaGuard, selection.current)
            }
        }
    }
}

private fun DesktopAppState.releaseDesktopAttempt(attempt: DesktopStartAttempt) {
    with(attempt) {
        progressOwner.get()?.takeIf { it.first === cancellation && it.second === progress }?.let {
            progressOwner.compareAndSet(it, null)
        }
        if (connectProgress === progress) connectProgress = null
        // Cancellation can happen before the coroutine starts. Release ownership on future completion.
        if (warpCancellation != null) warpFirstConnectCancellation.compareAndSet(warpCancellation, null)
        if (gfVpnStartOwner === cancellation) {
            gfVpnStartOwner = null
            gfVpnPreHandoverRefresh = null
            gfVpnStartInputs = null
            gfVpnStartCancelling = false
        }
        synchronized(operaAttemptLock) { operaAttemptInputsByOwner.remove(cancellation) }
        engineSwitch.releaseCancellation(cancellation)
    }
}

private suspend fun DesktopAppState.runDesktopAttempt(attempt: DesktopStartAttempt): DesktopEngineStartOutcome {
    val appState = this
    return with(attempt) {
        val resumed = selection.resumed
        val manualProfile = if (engineId == DesktopEngineOption.SINGBOX.name && selection.autoPriority == null) {
            resolveConfiguredSingbox().getOrNull()?.takeIf { it.isLocalProxy }
        } else {
            null
        }
        val routingFailure = if (manualProfile != null) null else desktopRoutingSetupFailure(engineId)
        val recovery = selection.recovery
        val outcome = if (routingFailure != null) {
            if (recovery == null) {
                failedBeforeStart(routingFailure).await()
            } else {
                recovery.rejectRoutingFailure(
                    policyRuntime, engineSwitch, cancellation, selection.retryGuard, routingFailure,
                    current = selection.current,
                    eligible = { recovery.eligibleOnCurrentNetwork(appState) },
                )
            }
        } else {
            val sessions = if (recovery == null) {
                switchSessions
            } else {
                listOf(
                    recovery.cleanupSession(
                        policyRuntime, cancellation, current = selection.current,
                        eligible = { recovery.eligibleOnCurrentNetwork(appState) },
                    ),
                )
            }
            engineSwitch.connect(
                engineId, sessions, cancellation, allowReplacement = !resumed, retryGuard = selection.retryGuard,
            ) {
                launchDesktopAttempt(attempt, manualProfile)
            }
        }
        if (recovery == null) outcome else outcome.withRecoveryCleanup(policyRuntime)
    }
}

private suspend fun DesktopAppState.launchDesktopAttempt(
    attempt: DesktopStartAttempt,
    manualProfile: SingboxDesktopProfile?,
): DesktopEngineStartOutcome = with(attempt) {
    if (cancellation.isCancelled || selection.recovery?.current(this@launchDesktopAttempt) == false) {
        return DesktopEngineStartOutcome.Cancelled
    }
    if (manualProfile != null) return startManualProxy(manualProfile, selection, cancellation)
    beginDesktopVpnStartup(attempt)
}

private suspend fun DesktopAppState.startManualProxy(
    manualProfile: SingboxDesktopProfile,
    selection: DesktopSelection,
    cancellation: DesktopEngineSwitch.Cancellation,
): DesktopEngineStartOutcome {
    if (!selection.current() || !cancellation.beginVerification()) {
        return DesktopEngineStartOutcome.Cancelled
    }
    return withContext(Dispatchers.IO) {
        try {
            val started = manualProxyOwner.start(manualProfile) {
                selection.current() &&
                    resolveConfiguredSingbox().getOrNull()?.sourceJson == manualProfile.sourceJson &&
                    cancellation.commit()
            }
            if (started) {
                DesktopEngineStartOutcome.Started
            } else {
                if (manualProxyOwner.snapshot().state == DesktopVpnController.State.STOPPED) {
                    cancellation.confirmCancelledStartupCleanup()
                    DesktopEngineStartOutcome.Cancelled
                } else {
                    DesktopEngineStartOutcome.Failed(false, "Не удалось остановить локальный прокси.")
                }
            }
        } catch (failure: Exception) {
            DesktopEngineStartOutcome.Failed(
                manualProxyOwner.snapshot().state == DesktopVpnController.State.STOPPED,
                failure.publicStartupReason("Не удалось запустить локальный прокси."),
            )
        }
    }
}
