package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.future.await
import kotlinx.coroutines.future.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.desktop.engines.singbox.AutoPolicyLoss
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.engines.singbox.ProtectedAutoStart
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.resolveDesktopWarpProfile
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.core.desktopIdentityBoundHandoverSupported
import ru.ozero.desktop.vpn.core.cancelKaringHandover
import ru.ozero.desktop.vpn.core.desktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.finishKaringHandover
import ru.ozero.desktop.vpn.core.startWithKaringHandover

internal fun desktopHandoverCleanupComplete(
    outcome: DesktopEngineStartOutcome,
    ownedCleanupComplete: Boolean,
): Boolean =
    (outcome as? DesktopEngineStartOutcome.Failed)?.cleanupComplete == true ||
        (outcome == DesktopEngineStartOutcome.Cancelled && ownedCleanupComplete)

internal fun publishWarpRegistration(
    job: Job,
    cancelled: AtomicBoolean,
    published: AtomicReference<Job?>,
    attemptCancelled: () -> Boolean = { false },
) {
    published.set(job)
    if (cancelled.get() || attemptCancelled()) job.cancel() else job.start()
}

internal class DesktopIpMetadataLookup(val job: Job, val engineId: String)

internal fun publishDesktopIpLookup(
    lookup: DesktopIpMetadataLookup,
    published: AtomicReference<DesktopIpMetadataLookup?>,
    isCurrent: () -> Boolean,
    onPublished: () -> Unit = {},
): Boolean {
    if (!isCurrent() || !published.compareAndSet(null, lookup)) {
        lookup.job.cancel()
        return false
    }
    lookup.job.invokeOnCompletion { published.compareAndSet(lookup, null) }
    if (!isCurrent() || published.get() !== lookup) {
        published.compareAndSet(lookup, null)
        lookup.job.cancel()
        return false
    }
    onPublished()
    if (!isCurrent() || published.get() !== lookup) {
        published.compareAndSet(lookup, null)
        lookup.job.cancel()
        return false
    }
    val started = lookup.job.start()
    if (!started) published.compareAndSet(lookup, null)
    return started
}

internal fun desktopConsentAfterRegistration(
    requested: Boolean,
    registrationRequired: Boolean,
    before: Set<DesktopVpnRouteOwner>?,
    after: Set<DesktopVpnRouteOwner>?,
): Boolean {
    if (!requested || !registrationRequired) return requested
    if (before == null || before.isEmpty() || before != after) return false
    return before.all { it.interfaceIndex != null }
}

internal fun desktopObservedHandoverRoute(
    interfaceName: String,
    observed: Set<DesktopVpnRouteOwner>?,
): DesktopVpnRouteOwner? = observed?.singleOrNull { it.interfaceName == interfaceName && it.interfaceIndex != null }

internal fun desktopConfirmedHandoverRoute(
    original: DesktopVpnRouteOwner,
    observed: Set<DesktopVpnRouteOwner>?,
): DesktopVpnRouteOwner? = desktopObservedHandoverRoute(original.interfaceName, observed)
    ?.takeIf { it == original.copy(handoverManager = null) }
    ?.copy(handoverManager = original.handoverManager)

internal fun desktopObservedHandoverPrompt(
    engineId: String,
    failure: DesktopEngineStartOutcome.Failed,
    observed: Set<DesktopVpnRouteOwner>?,
    autoPriority: List<String>? = null,
): DesktopRouteConflictPrompt? {
    if (!failure.cleanupComplete) return null
    val prompt = desktopRouteConflictPrompt(engineId, failure) ?: return null
    return prompt.copy(
        observedRoute = desktopObservedHandoverRoute(prompt.interfaceName, observed),
        observedRouteCount = observed?.size ?: 0,
        remainingAutoPriority = autoPriority?.dropWhile { it != engineId },
    )
}

private const val HANDOVER_ROUTE_CHANGED = "VPN изменился или его маршрут не удалось определить. Повторите подключение."
internal const val OPERA_ATTEMPT_CHANGED = "Настройки Opera изменились во время подключения. Повторите подключение."

private class DesktopSelection(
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

private fun handoverRouteChanged(autoPriority: List<String>?) = DesktopEngineStartOutcome.Failed(
    cleanupComplete = true,
    message = HANDOVER_ROUTE_CHANGED,
    errorCode = if (autoPriority == null) null else "ROUTING_POLICY_UNVERIFIED",
)

private typealias RegisteredDesktopAttempt = (
    DesktopConnectProgress,
    String,
    Boolean,
    DesktopVpnRouteOwner?,
    DesktopSelection,
    (DesktopEngineSwitch.Cancellation) -> Unit,
) -> CompletableFuture<DesktopEngineStartOutcome>

internal val DesktopAppState.startDesktopEngineAttempt: DesktopEngineAttemptStarter get() = { id, consent ->
    startRegisteredDesktopAttempt(id, consent, null, DesktopSelection()) { }
}

private fun DesktopAppState.startRegisteredDesktopAttempt(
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

private val DesktopAppState.prepareDesktopAttempt: RegisteredDesktopAttempt get() = attempt@{
        progress,
        engineId,
        consentHandover,
        confirmedOriginalRoute,
        selection,
        onRegistered
    ->
    if (desktopProbeBlocksConnection) return@attempt failedBeforeStart(desktopProbeBusyMessage)
    if (desktopBackupRestoring) {
        return@attempt CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
    }
    if (consentHandover && requiresManualPolicyHandover(engineId, confirmedOriginalRoute)) {
        return@attempt failedBeforeStart(
            "Правила маршрутизации изменились. Отключите конфликтующий VPN вручную и повторите подключение.",
        )
    }
    if (engineId == DesktopEngineOption.WARP.name && !warpCatalogUsable()) {
        // Do not treat a failed catalogue read as first use and silently replace the user's profiles.
        return@attempt failedBeforeStart(WARP_CATALOG_RECOVERY)
    }
    if (engineId == DesktopEngineOption.SINGBOX.name && !singboxAutomaticSelected &&
        manualSingboxProfileForStart?.isLocalProxy == true
    ) {
        if (selection.autoPriority != null) {
            return@attempt failedBeforeStart("Локальный прокси доступен только при ручном выборе sing-box.")
        }
        resolveConfiguredSingbox().exceptionOrNull()?.let { failure ->
            return@attempt failedBeforeStart(failure.message ?: "Не удалось выбрать локальный прокси.")
        }
    }
    val operaGuard = if (operaUsedByAttempt(engineId)) selection.operaGuard ?: captureOperaAttempt() else null
    val cancellation = engineSwitch.registerCancellation(engineId)
        ?: return@attempt CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
    val warpCancellation = AtomicBoolean(false).takeIf { engineId == DesktopEngineOption.WARP.name }
    if (warpCancellation != null && !warpFirstConnectCancellation.compareAndSet(null, warpCancellation)) {
        engineSwitch.releaseCancellation(cancellation)
        return@attempt CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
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
    val initialRoute = AtomicReference<Set<DesktopVpnRouteOwner>?>(null)
    val appState = this
    coroutineScope.future {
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
                if (cancellation.isCancelled) {
                    return@connect DesktopEngineStartOutcome.Cancelled
                }
                if (recovery != null && !recovery.current(appState)) {
                    return@connect DesktopEngineStartOutcome.Cancelled
                }
                if (manualProfile != null) {
                    if (!selection.current() || !cancellation.beginVerification()) {
                        return@connect DesktopEngineStartOutcome.Cancelled
                    }
                    return@connect withContext(Dispatchers.IO) {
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
                                failure.message ?: "Не удалось запустить локальный прокси.",
                            )
                        }
                    }
                }
                val metadataRequestGeneration = if (resumed) {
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
                var registrationRequired = false
                var routesBeforeRegistration: Set<DesktopVpnRouteOwner>? = null
                val warpProfileForAttempt = if (engineId == DesktopEngineOption.WARP.name) {
                    if (!warpRuntimeSupport.canConnect) {
                        return@connect DesktopEngineStartOutcome.Failed(
                            true,
                            warpRuntimeSupport.connectionUnavailableReason,
                        )
                    }
                    val selected = resolveDesktopWarpProfile(warpProfiles, preferredWarpProfileId)
                    if (selected != null) {
                        selected
                    } else {
                        if (warpRegistrationJob?.isActive == true) {
                            return@connect DesktopEngineStartOutcome.Failed(
                                true,
                                "Регистрация WARP уже выполняется.",
                            )
                        }
                        if (systemVpn) {
                            progress.advance(DesktopConnectPhase.ROUTES)
                            routesBeforeRegistration = withTimeoutOrNull(3_000) {
                                runInterruptible(Dispatchers.IO) { takeoverRouteSnapshot() }
                            }
                            initialRoute.set(routesBeforeRegistration)
                            if (cancellation.isCancelled) {
                    return@connect DesktopEngineStartOutcome.Cancelled
                }
                            registrationRequired = consentHandover || selection.allowVerifiedKaring
                        }
                        if (confirmedOriginalRoute != null &&
                            desktopConfirmedHandoverRoute(confirmedOriginalRoute, routesBeforeRegistration) == null
                        ) {
                            return@connect handoverRouteChanged(autoPriority)
                        }
                        if (cancellation.isCancelled) {
                    return@connect DesktopEngineStartOutcome.Cancelled
                }
                        if (systemVpn) progress.advance(DesktopConnectPhase.PREPARING)
                        withContext(Dispatchers.Main) {
                            beginWarpRegistration()
                        }
                        if (cancellation.isCancelled) {
                            withContext(Dispatchers.Main) { finishWarpRegistration() }
                            return@connect DesktopEngineStartOutcome.Cancelled
                        }
                        try {
                            supervisorScope {
                                val registration = async(start = CoroutineStart.LAZY) {
                                    warpFirstConnect.resolve(
                                        selectedProfile = {
                                            resolveDesktopWarpProfile(warpProfiles, preferredWarpProfileId)
                                        },
                                        saveProfile = { persistRegisteredWarpProfile(it, selection.current) },
                                    ) { progress -> updateWarpRegistration(progress) }
                                }
                                warpRegistrationJob = registration
                                publishWarpRegistration(
                                    registration,
                                    checkNotNull(warpCancellation),
                                    warpFirstConnectRegistration,
                                    { cancellation.isCancelled },
                                )
                                try {
                                    registration.await()
                                } finally {
                                    warpFirstConnectRegistration.compareAndSet(registration, null)
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            if (warpRegistrationJob?.isCancelled == true) {
                                return@connect DesktopEngineStartOutcome.Cancelled
                            }
                            throw cancelled
                        } catch (failure: Exception) {
                            recordDesktopFailure("WARP", "Profile registration failed", failure)
                            return@connect DesktopEngineStartOutcome.Failed(
                                true,
                                "Не удалось получить WARP-конфигурацию. Источники недоступны или вернули неверный профиль.",
                            )
                        } finally {
                            withContext(NonCancellable + Dispatchers.Main) {
                                finishWarpRegistration()
                            }
                        }
                    }
                } else {
                    null
                }
                val currentWarpProfile = if (engineId == DesktopEngineOption.WARP.name) {
                    val latest = resolveDesktopWarpProfile(
                        warpProfiles,
                        preferredWarpProfileId,
                    )
                    if (latest?.id != warpProfileForAttempt?.id || !selection.current()) {
                        return@connect DesktopEngineStartOutcome.Cancelled
                    }
                    latest
                } else {
                    null
                }
                if (cancellation.isCancelled) {
                    return@connect DesktopEngineStartOutcome.Cancelled
                }
                var handoverCleanupComplete = false
                var karingReleased = false
                var takeoverRoutes: Set<DesktopVpnRouteOwner> = emptySet()
                try {
                    var observed: Set<DesktopVpnRouteOwner>? = null
                    // Capture before handover so a VPN arriving during handover cannot become baseline.
                    if (systemVpn) {
                        progress.advance(DesktopConnectPhase.ROUTES)
                        observed = withTimeoutOrNull(3_000) {
                            runInterruptible(Dispatchers.IO) { takeoverRouteSnapshot() }
                        }
                        initialRoute.set(observed)
                        takeoverRoutes = desktopTakeoverBaseline(observed)
                    }
                    if (recovery != null) {
                        if (observed?.isEmpty() != true) return@connect handoverRouteChanged(autoPriority)
                        val eligible = withContext(Dispatchers.IO) {
                            recovery.eligibleOnCurrentNetwork(appState)
                        }
                        if (!eligible || !recovery.current(appState) || cancellation.isCancelled) {
                            return@connect DesktopEngineStartOutcome.Cancelled
                        }
                        if (recovery.loss == AutoPolicyLoss.EGRESS_UNREACHABLE) {
                            recovery.previous.history.record(
                                recovery.previous.owner.engineId,
                                DesktopEngineStartOutcome.Failed(true, "Нет доступа в интернет.", "EGRESS_UNREACHABLE"),
                            )
                        }
                    } else if (observed?.isEmpty() != true || consentHandover) {
                        cancellation.protectedAutoStart = null
                    }
                    val confirmedRoute = confirmedOriginalRoute?.let { desktopConfirmedHandoverRoute(it, observed) }
                    val routeUnavailable = !systemVpn || confirmedRoute == null
                    val routeChangedDuringRegistration = registrationRequired && routesBeforeRegistration != observed
                    if (confirmedOriginalRoute != null &&
                        (routeUnavailable || routeChangedDuringRegistration)
                    ) {
                        return@connect handoverRouteChanged(autoPriority)
                    }
                    val effectiveConsent = desktopConsentAfterRegistration(
                        consentHandover, registrationRequired, routesBeforeRegistration, observed,
                    ) &&
                        (
                            !systemVpn ||
                                confirmedRoute?.interfaceIndex != null ||
                                (observed?.size == 1 && observed.single().interfaceIndex != null)
                            )
                    // Linux helper consent is bound to the observed interface identity and manager.
                    // Never pass it an ambiguous owner or reuse a grant consumed by Karing.
                    val linuxHandoverIdentity = confirmedRoute?.takeIf {
                        it.handoverManager in setOf(
                            "network-manager", "systemd-openvpn", "systemd-wg-quick", "systemd-awg-quick",
                        ) &&
                            observed?.size == 1
                    }
                    val identityCapablePath = desktopIdentityBoundHandoverSupported(engineId)
                    val linuxRouteHandover = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
                    val karingConsent = desktopConsentAfterRegistration(
                        consentHandover || selection.allowVerifiedKaring,
                        registrationRequired, routesBeforeRegistration, observed,
                    ) &&
                        (confirmedRoute == null || confirmedRoute.handoverManager == "karing")
                    var helperConsent = effectiveConsent &&
                        (
                            !systemVpn ||
                                (!linuxRouteHandover && confirmedRoute == null) ||
                                (linuxRouteHandover && linuxHandoverIdentity != null && identityCapablePath)
                            )
                    if (effectiveConsent || karingConsent) {
                        karingStartupSetupFailure(engineId)?.let {
                            return@connect DesktopEngineStartOutcome.Failed(true, it)
                        }
                    }
                    val started = startWithKaringHandover(
                        karingConsent,
                        systemVpn = systemVpn,
                        engineId = engineId,
                        handover = karingHandover,
                        expectedRoute = confirmedRoute?.takeIf { karingConsent }?.copy(handoverManager = null)
                            ?: observed?.singleOrNull().takeIf { registrationRequired && karingConsent },
                        onHandoverReleased = {
                            karingReleased = true
                            progress.evidence.karingReleased(linuxRouteHandover)
                            helperConsent = false
                            val released = confirmedRoute ?: observed?.singleOrNull()
                            if (released != null) {
                                takeoverRoutes = takeoverRoutes - released.copy(handoverManager = null)
                            }
                        },
                        isCancelled = { cancellation.isCancelled },
                        validateBeforeHandover = {
                            when {
                                operaGuard != null && operaAttemptChanged(operaGuard) -> OPERA_ATTEMPT_CHANGED
                                engineId == DesktopEngineOption.GFVPN.name && gfVpnAttemptInputsChanged(cancellation) ->
                                    "Настройки gfVPN изменились. Повторите подключение."
                                else -> karingStartupSetupFailure(engineId)
                                    ?: expectedPolicyEngineId?.let { karingPolicySetupFailure(it) }
                            }
                        },
                        prepareBeforeHandover = if (engineId == DesktopEngineOption.GFVPN.name &&
                            autoPriority == null
                        ) {
                            { prepareGfVpnHandoverRefresh(cancellation) }
                        } else {
                            null
                        },
                        onRestoreResult = progress.evidence::karingRestore,
                    ) {
                        val stale = recovery != null && (!selection.current() || !canStartUnderAutoGuard(engineId))
                        val start = if (cancellation.isCancelled || stale) {
                            cancellation.confirmCancelledStartupCleanup()
                            null
                        } else if (operaGuard != null && operaAttemptChanged(operaGuard)) {
                            failedBeforeStart(OPERA_ATTEMPT_CHANGED)
                        } else {
                            progress.advance(DesktopConnectPhase.STARTING)
                            startIdleDesktopEngineAttempt(
                                engineId, helperConsent, currentWarpProfile, cancellation, linuxHandoverIdentity,
                                operaInputs = operaGuard?.inputs,
                            )
                        }
                        if (start != null && cancellation.isCancelled) cancelDesktopEngineOwner(engineId)
                        start?.await() ?: DesktopEngineStartOutcome.Cancelled
                    }
                    if (started != DesktopEngineStartOutcome.Started) {
                        handoverCleanupComplete =
                            (started as? DesktopEngineStartOutcome.Failed)?.cleanupComplete == true
                        return@connect started
                    }
                    if (!cancellation.beginVerification()) {
                        handoverCleanupComplete = disconnectDesktopStartupOwner(
                            policyRuntime, policyRuntime.currentPolicySession, engineId,
                            expectedPolicyEngineId, engineSwitch, switchSessionsByOwner,
                        )
                        return@connect if (handoverCleanupComplete) {
                            DesktopEngineStartOutcome.Cancelled
                        } else {
                            DesktopEngineStartOutcome.Failed(false, "Не удалось очистить отменённое подключение.")
                        }
                    }
                    progress.advance(DesktopConnectPhase.VERIFYING)
                    if (systemVpn) {
                        takeoverRoutes = desktopTakeoverBaselineAfterStart(takeoverRoutes, helperConsent)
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

                    var ownedCleanupComplete = false
                    val verificationSession = policyRuntime.currentPolicySession
                    var verificationResult: LinuxPolicyProbeResult? = null
                    val finalized = finalizeDesktopPolicyStart(
                        runtime = policyRuntime,
                        expectedPolicyEngineId = expectedPolicyEngineId,
                        probe = policyProbe,
                        // A manual handover must not strand the user after Karing was confirmed gone.
                        retryEndpointFailures = autoPriority != null || (linuxRouteHandover && karingReleased),
                        onProbeResult = {
                            verificationResult = it
                            recordLinuxProbeReason(it)
                        },
                        advance = { session, result ->
                            if (engineId == DesktopEngineOption.WARP.name && expectedPolicyEngineId == null) {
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
                        },
                        disconnect = { session ->
                            disconnectDesktopStartupOwner(
                                policyRuntime,
                                session,
                                engineId,
                                expectedPolicyEngineId,
                                engineSwitch,
                                switchSessionsByOwner,
                                onOwnedCleanupComplete = { ownedCleanupComplete = true },
                            )
                        },
                        onActive = active@{ result ->
                            val effectiveResult = if (
                                engineId == DesktopEngineOption.WARP.name &&
                                expectedPolicyEngineId == null &&
                                System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
                            ) {
                                verifyStandaloneWindowsWarp(cancellation, metadataRequestGeneration) ?: result
                            } else {
                                result
                            }
                            if (expectedPolicyEngineId == null) verificationResult = effectiveResult
                            if (effectiveResult != null || expectedPolicyEngineId == null) {
                                recordDesktopEvent(
                                    if (effectiveResult is LinuxPolicyProbeResult.Unavailable) {
                                        DesktopLogStore.Level.WARN
                                    } else {
                                        DesktopLogStore.Level.INFO
                                    },
                                    engineId,
                                    when (effectiveResult) {
                                        is LinuxPolicyProbeResult.Verified -> "Доступ в интернет проверен."
                                        is LinuxPolicyProbeResult.Unavailable -> effectiveResult.message
                                        else -> if (engineId == DesktopEngineOption.WARP.name) {
                                            "WARP подключён; доступ в интернет пока не проверен."
                                        } else if (engineId == DesktopEngineOption.BYEDPI.name && systemVpn) {
                                            "ByeDPI подключён; доступ в интернет пока не проверен."
                                        } else {
                                            "Локальный режим ByeDPI без внешнего VPN."
                                        }
                                    },
                                )
                                return@active
                            }
                            lateinit var lookup: DesktopIpMetadataLookup
                            lateinit var lookupJob: Job
                            lookupJob = coroutineScope.launch(start = CoroutineStart.LAZY) {
                                try {
                                    val metadata = desktopIpInfoProvider.fetch().getOrNull()
                                    withContext(Dispatchers.IO) {
                                        runCatching {
                                            desktopLogStore.append(
                                                if (metadata == null) {
                                                    DesktopLogStore.Level.WARN
                                                } else {
                                                    DesktopLogStore.Level.INFO
                                                },
                                                "Connection",
                                                if (metadata == null) {
                                                    "Connection IP metadata unavailable"
                                                } else {
                                                    "Connection IP metadata retrieved"
                                                },
                                            )
                                        }
                                    }
                                    withContext(Dispatchers.Main) {
                                        if (desktopIpMetadataRequestGeneration.get() == metadataRequestGeneration) {
                                            desktopConnectionIpMetadata =
                                                DesktopConnectionIpMetadata(engineId, metadata)
                                        }
                                    }
                                } finally {
                                    // A reconnect may already have a new lookup for the same engine.
                                    desktopIpMetadataLookup.compareAndSet(lookup, null)
                                }
                            }
                            lookup = DesktopIpMetadataLookup(lookupJob, engineId)
                            publishDesktopIpLookup(
                                lookup,
                                desktopIpMetadataLookup,
                                isCurrent = {
                                    !cancellation.isCancelled &&
                                        desktopIpMetadataRequestGeneration.get() == metadataRequestGeneration
                                },
                            )
                        },
                    )
                    handoverCleanupComplete = desktopHandoverCleanupComplete(finalized, ownedCleanupComplete)
                    if (finalized !is DesktopEngineStartOutcome.Started) {
                        progress.evidence.internetResult(
                            linuxRouteHandover, expectedPolicyEngineId, false, verificationResult,
                        )
                    }
                    if (finalized == DesktopEngineStartOutcome.Cancelled) return@connect finalized
                    if (finalized is DesktopEngineStartOutcome.Failed && finalized.errorCode == "EGRESS_UNREACHABLE") {
                        recordDesktopEvent(DesktopLogStore.Level.WARN, engineId, finalized.message)
                        return@connect finalized
                    }
                    if (finalized !is DesktopEngineStartOutcome.Started) {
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
                        return@connect finalized
                    }
                    if (!cancellation.commit()) {
                        handoverCleanupComplete = disconnectDesktopStartupOwner(
                            policyRuntime, policyRuntime.currentPolicySession, engineId,
                            expectedPolicyEngineId, engineSwitch, switchSessionsByOwner,
                        )
                        return@connect if (handoverCleanupComplete) {
                            DesktopEngineStartOutcome.Cancelled
                        } else {
                            DesktopEngineStartOutcome.Failed(false, "Не удалось очистить отменённое подключение.")
                        }
                    }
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
                } finally {
                    progress.evidence.karingRestore(finishKaringHandover(karingHandover))
                }
            }
        }
        if (recovery == null) outcome else outcome.withRecoveryCleanup(policyRuntime)
    }.whenComplete { _, _ ->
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
    }.whenComplete { result, _ ->
        val failedOutcome = result as? DesktopEngineStartOutcome.Failed
        if (failedOutcome != null && selection.recovery == null) {
            desktopObservedHandoverPrompt(engineId, failedOutcome, initialRoute.get(), autoPriority)?.let {
                queueDesktopHandoverPrompt(cancellation, it, selection.operaGuard ?: operaGuard, selection.current)
            }
        }
    }
}

internal fun DesktopAppState.queueDesktopHandoverPrompt(
    owner: DesktopEngineSwitch.Cancellation,
    prompt: DesktopRouteConflictPrompt,
    operaGuard: OperaAttemptGuard? = null,
    selectionCurrent: () -> Boolean = { true },
) {
    SwingUtilities.invokeLater {
        engineSwitch.ifLatestAttempt(owner) {
            if (!selectionCurrent()) return@ifLatestAttempt
            handoverSelectionCurrent = prompt to selectionCurrent
            handoverRetryGuard = prompt to engineSwitch.retryGuard(owner, switchSessions)
            handoverOperaGuard = operaGuard?.let { prompt to it }
            handoverPrompt = prompt
            handoverRetryError = null
            handoverRetryInProgress = false
        }
    }
}

internal fun DesktopAppState.retryDesktopHandover(
    prompt: DesktopRouteConflictPrompt,
    control: DesktopHandoverRetryControl? = null,
): CompletableFuture<DesktopEngineStartOutcome> =
    prompt.observedRoute?.takeIf { prompt.canAutomaticallyHandover }
        ?.let { retryDesktopSelection(prompt, it.copy(handoverManager = prompt.handoverManager.wireValue), control) }
        ?: CompletableFuture.completedFuture(DesktopEngineStartOutcome.Failed(true, HANDOVER_ROUTE_CHANGED))

/** The user has disabled the conflicting VPN themselves; never request helper handover consent. */
internal fun DesktopAppState.retryDesktopManualHandover(
    prompt: DesktopRouteConflictPrompt,
    control: DesktopHandoverRetryControl? = null,
): CompletableFuture<DesktopEngineStartOutcome> =
    retryDesktopSelection(prompt, null, control)

private fun DesktopAppState.retryDesktopSelection(
    prompt: DesktopRouteConflictPrompt,
    confirmedRoute: DesktopVpnRouteOwner?,
    control: DesktopHandoverRetryControl?,
): CompletableFuture<DesktopEngineStartOutcome> {
    val currentSelection = handoverSelectionCurrent
    if (currentSelection != null && (currentSelection.first !== prompt || !currentSelection.second())) {
        return CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
    }
    val guard = handoverRetryGuard?.takeIf { it.first == prompt }?.second
    val operaGuard = handoverOperaGuard?.takeIf { it.first === prompt }?.second
    if (operaGuard != null && operaUsedByAttempt(prompt.engineId) && operaAttemptChanged(operaGuard)) {
        return failedBeforeStart(OPERA_ATTEMPT_CHANGED)
    }
    val priority = prompt.remainingAutoPriority
    val mismatchedEngine = priority != null && priority.firstOrNull() != prompt.engineId
    if (autoConnectPending || desktopBackupRestoring || mismatchedEngine) {
        return CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
    }
    if (priority == null) {
        val owner = AtomicReference<DesktopEngineSwitch.Cancellation?>()
        control?.let { retryControl ->
            retryControl.bind {
                owner.get()?.let { token ->
                    cancelHandoverOwnedAttempt(token, prompt, retryControl)
                } == true
            }
        }
        return startRegisteredDesktopAttempt(
            prompt.engineId, confirmedRoute != null, confirmedRoute,
            DesktopSelection(resumed = true, retryGuard = guard, operaGuard = operaGuard),
        ) { owner.set(it) }
    }
    homeFailureCleanupComplete = false
    return startDesktopSelection(priority, null, prompt, confirmedRoute, guard, operaGuard, control) { attempt ->
        control?.bind { autoConnectCoordinator.cancel(attempt) }
    }.thenApply { result ->
        when (result) {
            is DesktopAutoConnectCoordinator.Result.Connected -> DesktopEngineStartOutcome.Started
            is DesktopAutoConnectCoordinator.Result.Exhausted ->
                DesktopEngineStartOutcome.Failed(result.cleanupComplete, result.lastFailure)
            is DesktopAutoConnectCoordinator.Result.Blocked -> DesktopEngineStartOutcome.Failed(false, result.message)
            DesktopAutoConnectCoordinator.Result.Cancelled -> DesktopEngineStartOutcome.Cancelled
            DesktopAutoConnectCoordinator.Result.AlreadyRunning -> DesktopEngineStartOutcome.Rejected
        }
    }
}

internal fun DesktopAppState.cancelHandoverOwnedAttempt(
    owner: DesktopEngineSwitch.Cancellation,
    prompt: DesktopRouteConflictPrompt,
    control: DesktopHandoverRetryControl,
): Boolean {
    if (handoverPrompt !== prompt || handoverActiveControl !== control) return false
    val progress = progressOwner.get()?.takeIf { it.first === owner && connectProgress === it.second }?.second
    val cancelled = engineSwitch.cancelAttempt(owner) {
        cancelKaringHandover(owner.engineId)
        cancelDesktopEngineOwner(owner.engineId)
    }
    if (cancelled) progress?.requestCancellation()
    return cancelled
}

internal val DesktopAppState.startDesktopEngine: (String) -> CompletableFuture<DesktopEngineStartOutcome> get() = {
    startDesktopEngineAttempt(it, false)
}

internal tailrec fun isStartCancellation(failure: Throwable?): Boolean = when (failure) {
    is CompletionException, is ExecutionException -> isStartCancellation(failure.cause)
    else -> failure is CancellationException
}

internal fun engineStartError(
    result: DesktopEngineStartOutcome?,
    failure: Throwable?,
    fallback: String,
    exceptionFallback: String = fallback,
    rejected: String = fallback,
    cancelled: String? = null,
): String? {
    val message = if (failure != null) {
        if (isStartCancellation(failure)) cancelled else failure.message ?: exceptionFallback
    } else {
        when (result) {
            DesktopEngineStartOutcome.Started -> null
            DesktopEngineStartOutcome.Cancelled -> cancelled
            DesktopEngineStartOutcome.Rejected -> rejected
            is DesktopEngineStartOutcome.Failed -> result.message
            null -> fallback
        }
    }
    return message?.let(::safeEngineStartMessage)?.ifBlank { fallback }
}

private fun safeEngineStartMessage(message: String): String {
    val withoutUrls = message.replace(Regex("(?i)\\b[a-z][a-z0-9+.-]*://[^\\s\"']+"), "<redacted-url>")
    return DesktopLogStore.sanitizeForDisplay(withoutUrls)
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(300)
}

internal val DesktopAppState.connectGfVpn: () -> Unit get() = connect@{
    if (gfVpnOperationPending || gfVpnBusy || gfVpnAutoRefreshPending) return@connect
    gfVpnError = null
    startDesktopEngine(DesktopEngineOption.GFVPN.name).whenComplete { result, failure ->
        SwingUtilities.invokeLater {
            gfVpnError = engineStartError(result, failure, "Не удалось подключить gfVPN.")
            proxyConnectionSnapshot = policyRuntime.snapshot()
        }
    }
}

internal val DesktopAppState.connectByeDpi: () -> Unit get() = {
    byeDpiFailure = null
    byeDpiOperationPending = true
    val start = try {
        startDesktopEngine(DesktopEngineOption.BYEDPI.name)
    } catch (failure: Exception) {
        byeDpiOperationPending = false
        throw failure
    }
    start.whenComplete { result, failure ->
        SwingUtilities.invokeLater {
            byeDpiOperationPending = false
            byeDpiState = if (DesktopEngineSessionVerifier.isPolicyByeDpiEngine(proxyConnectionSnapshot.engineId)) {
                proxyConnectionSnapshot.state
            } else {
                byeDpiRuntime.state
            }
            byeDpiFailure = engineStartError(
                result,
                failure,
                fallback = "Не удалось запустить ByeDPI.",
                exceptionFallback = "Не удалось безопасно запустить ByeDPI.",
                rejected = "Другое переключение уже выполняется.",
            )
        }
    }
}

internal val DesktopAppState.connectFptn: () -> Unit get() = {
    fptnConnectionError = null
    startDesktopEngine(DesktopEngineOption.FPTN.name).whenComplete { result, failure ->
        SwingUtilities.invokeLater {
            fptnSnapshot = fptnConnection.snapshot()
            fptnConnectionError = engineStartError(
                result,
                failure,
                fallback = "Не удалось подключить FPTN.",
                exceptionFallback = "Не удалось безопасно подключить FPTN.",
                rejected = "Другое переключение уже выполняется.",
            )
        }
    }
}

internal val DesktopAppState.connectDesktopEngine: () -> Unit get() = desktopConnectAction(userInitiated = true)

internal val DesktopAppState.autoConnectDesktopEngine: () -> Unit get() = desktopConnectAction(userInitiated = false)

private fun DesktopAppState.desktopConnectAction(
    userInitiated: Boolean,
): () -> Unit = connectDesktopEngine@{
    if (desktopBackupRestoring || autoConnectPending || autoConnectCoordinator.isClosing) return@connectDesktopEngine
    if (desktopProbeBlocksConnection) {
        profileError = desktopProbeBusyMessage
        return@connectDesktopEngine
    }
    val manualEngineId = userPreferences.effectiveManualEngineId()
    val readiness = manualEngineId?.let { desktopEngineReadiness }
    homeFailureCleanupComplete = false
    homeCancelledAttempt = false
    val setupMessage = manualEngineId?.let { readiness?.setupMessage(it) }
    if (setupMessage != null) {
        profileError = setupMessage
        recordDesktopEvent(
            DesktopLogStore.Level.WARN,
            desktopEngineLogLabel(manualEngineId),
            "connect_blocked reason=engine_not_configured engine=$manualEngineId run=$desktopConnectionRunId; " +
                setupMessage,
        )
        return@connectDesktopEngine
    }
    if (manualEngineId == DesktopEngineOption.WARP.name) {
        windowsWarpRoutingFailure(manualEngineId, selectedWarpProfile)?.let { failure ->
            profileError = failure
            recordDesktopEvent(
                DesktopLogStore.Level.WARN,
                desktopEngineLogLabel(manualEngineId),
                "connect_blocked reason=unsupported_warp_routing engine=$manualEngineId run=$desktopConnectionRunId; " +
                    failure,
            )
            return@connectDesktopEngine
        }
    }
    val priority = manualEngineId?.let(::listOf) ?: userPreferences.engineAutoPriority.toList()
    startDesktopSelection(priority, manualEngineId, allowVerifiedKaring = userInitiated && manualEngineId != null)
}

internal fun DesktopAppState.scheduleDesktopAutoContinuation() {
    if (autoConnectPending) return
    autoContinuation.scheduleAutoLoss(
        runtime = policyRuntime,
        next = { it.nextOnCurrentNetwork(this) },
        dispatch = { action -> SwingUtilities.invokeLater(action) },
        background = { action -> coroutineScope.launch(Dispatchers.IO) { action() } },
        current = { recovery ->
            !autoConnectPending && recovery.current(this) && engineSwitch.isLatestAttempt(recovery.previous.owner)
        },
        start = { recovery ->
            startDesktopSelection(
                priority = listOf(recovery.next),
                manualEngineId = null,
                retryGuard = DesktopEngineSwitch.RetryGuard(recovery.previous.owner, emptySet()),
                recovery = recovery,
            )
        },
    )
}

private fun DesktopAppState.recordDesktopSelectionOutcome(
    engine: String,
    outcome: DesktopEngineStartOutcome,
    selection: DesktopSelection,
    owner: AtomicReference<DesktopEngineSwitch.Cancellation?>,
    manualEngineId: String?,
    pass: DesktopAutoPass,
    history: Lazy<DesktopAutoHistory.Selection>,
) {
    val confirmed = selection.verified.get()?.takeIf {
        it.first === owner.get() && it.first.engineId == engine && outcome == DesktopEngineStartOutcome.Started
    }
    if (manualEngineId == null || outcome == DesktopEngineStartOutcome.Started) {
        history.value.record(engine, outcome, verified = confirmed != null)
    }
    val session = confirmed?.second ?: return
    if (manualEngineId != null || confirmed.first.protectedAutoStart == null) return
    if (policyRuntime.currentPolicySession === session) {
        autoContinuation.set(DesktopAutoContinuation(confirmed.first, session, pass, history.value))
    }
}

private fun DesktopAppState.desktopSelectionProtection(
    recovery: DesktopAutoRecovery?,
    manualEngineId: String?,
    route: DesktopVpnRouteOwner?,
    history: Lazy<DesktopAutoHistory.Selection>,
    pass: DesktopAutoPass,
    engineId: String,
    eligible: (String) -> Boolean,
): ProtectedAutoStart? {
    if (recovery != null) return ProtectedAutoStart(recovery.previous.session)
    if (manualEngineId != null || route != null || !history.value.knownNetwork) return null
    val target = runCatching {
        pass.transition(engineId, eligible, this::supportsProtectedAuto, this::canStartUnderAutoGuard)
    }.getOrNull()
    return if (target != null) ProtectedAutoStart() else null
}

private fun DesktopAppState.cancelDesktopSelectionEngine(
    owner: AtomicReference<DesktopEngineSwitch.Cancellation?>,
    engineId: String,
    retryPrompt: DesktopRouteConflictPrompt?,
    retryControl: DesktopHandoverRetryControl?,
): Boolean =
    owner.get()?.takeIf { it.engineId == engineId }?.let { token ->
        if (retryPrompt != null && retryControl != null) {
            cancelHandoverOwnedAttempt(token, retryPrompt, retryControl)
        } else {
            engineSwitch.cancelAttempt(token) {
                cancelKaringHandover(engineId)
                cancelDesktopEngineOwner(engineId)
            }
        }
    } == true

private fun DesktopAppState.startDesktopSelection(
    priority: List<String>,
    manualEngineId: String?,
    retryPrompt: DesktopRouteConflictPrompt? = null,
    confirmedRoute: DesktopVpnRouteOwner? = null,
    retryGuard: DesktopEngineSwitch.RetryGuard? = null,
    retryOperaGuard: OperaAttemptGuard? = null,
    retryControl: DesktopHandoverRetryControl? = null,
    allowVerifiedKaring: Boolean = false,
    recovery: DesktopAutoRecovery? = null,
    onCoordinatorAttempt: (CompletableFuture<DesktopAutoConnectCoordinator.Result>) -> Unit = {},
): CompletableFuture<DesktopAutoConnectCoordinator.Result> {
    autoContinuation.set(null)
    val pass = recovery?.previous?.pass ?: DesktopAutoPass(priority)
    val operaGuard = retryOperaGuard ?: captureOperaAttempt()
    val expectedPriority = userPreferences.engineAutoPriority.toList()
    val configurationRevision = autoHistory.revision()
    val selectionCurrent = {
        desktopSelectionCurrent(configurationRevision, recovery, manualEngineId, expectedPriority)
    }
    val selection = DesktopSelection(
        priority.takeIf { manualEngineId == null }, retryPrompt != null || recovery != null, retryGuard, operaGuard,
        allowVerifiedKaring, selectionCurrent, recovery,
    )
    val owner = AtomicReference<DesktopEngineSwitch.Cancellation?>()
    val autoHistorySelection = lazy {
        autoHistory.selection(DesktopPhysicalNetworkFingerprint.currentForPolicy(), priority)
    }
    val eligible: (String) -> Boolean = { candidate ->
        (manualEngineId != null || candidate in autoHistorySelection.value.candidates) &&
            desktopSelectionAvailable(candidate)
    }
    autoConnectPending = true
    profileError = null
    val attempt = autoConnectCoordinator.connect(
        priority = priority,
        eligible = eligible,
        allowFallback = selection.autoPriority != null && recovery == null,
        selectionCurrent = {
            selectionCurrent() &&
                autoHistorySelection.value.isCurrent() &&
                autoHistorySelection.value.sameNetwork(DesktopPhysicalNetworkFingerprint.currentForPolicy())
        },
        onOutcome = { engine, outcome ->
            recordDesktopSelectionOutcome(
                engine, outcome, selection, owner, manualEngineId, pass, autoHistorySelection,
            )
        },
        noEligibleEngineMessage = DesktopAutoConnectCoordinator.noEligibleEngineMessage(
            priority = priority,
            manualEngineId = manualEngineId,
            warpCanConnect = warpRuntimeSupport.canConnect,
            warpUnavailableReason = warpRuntimeSupport.connectionUnavailableReason,
        ),
        start = { engineId ->
            owner.set(null)
            // The grant belongs to one attempt. Later candidates must perform their own preflight.
            val route = confirmedRoute?.takeIf { engineId == retryPrompt?.engineId }
            val protection = desktopSelectionProtection(
                recovery, manualEngineId, route, autoHistorySelection, pass, engineId, eligible,
            )
            startRegisteredDesktopAttempt(engineId, route != null, route, selection) {
                it.protectedAutoStart = protection
                owner.set(it)
            }
        },
        cancelEngine = { engineId ->
            cancelDesktopSelectionEngine(owner, engineId, retryPrompt, retryControl)
        },
    )
    onCoordinatorAttempt(attempt)
    return attempt.whenComplete { result, failure ->
        SwingUtilities.invokeLater {
            finishDesktopConnect(result, failure, manualEngineId)
        }
    }
}

internal fun DesktopAppState.finishDesktopConnect(
    result: DesktopAutoConnectCoordinator.Result?,
    failure: Throwable?,
    manualEngineId: String?,
) {
    autoConnectPending = false
    val component = desktopEngineLogLabel(manualEngineId)
    if (isStartCancellation(failure) || result == DesktopAutoConnectCoordinator.Result.Cancelled) {
        recordDesktopEvent(DesktopLogStore.Level.INFO, component, "connect phase=SELECTION outcome=cancelled")
    } else if (failure != null) {
        recordDesktopFailure(component, "connect phase=SELECTION outcome=failed code=SELECTION_FAILED", failure)
    }
    homeCancelledAttempt = isStartCancellation(failure) || result == DesktopAutoConnectCoordinator.Result.Cancelled
    homeFailureCleanupComplete = failure == null &&
        (result as? DesktopAutoConnectCoordinator.Result.Exhausted)?.cleanupComplete == true
    if (resumeQueuedHomeSwitch(result, failure)) return
    homeSwitchSelection = null
    profileError = autoConnectFeedback(
        result,
        failure,
    ) ?: if (result is DesktopAutoConnectCoordinator.Result.Connected &&
        policyRuntime.currentPolicySession?.ipv4Only == true
    ) {
        "Движок работает только по IPv4. Публичный IPv6 заблокирован для защиты соединения."
    } else {
        null
    }
    profileError?.let { message ->
        recordDesktopEvent(DesktopLogStore.Level.WARN, desktopEngineLogLabel(manualEngineId), message)
    }
}

private fun DesktopAppState.resumeQueuedHomeSwitch(
    result: DesktopAutoConnectCoordinator.Result?,
    failure: Throwable?,
): Boolean {
    if (!homeSwitchQueued) return false
    homeSwitchQueued = false
    if (homeSwitchSelection == null || failure != null || autoConnectCoordinator.isClosing) return false
    if (result != DesktopAutoConnectCoordinator.Result.Cancelled &&
        result !is DesktopAutoConnectCoordinator.Result.Connected
    ) {
        return false
    }
    connectDesktopEngine()
    if (!autoConnectPending) homeSwitchSelection = null
    return true
}

internal fun autoConnectFeedback(
    result: DesktopAutoConnectCoordinator.Result?,
    failure: Throwable?,
): String? = when {
    failure != null ->
        "Не удалось получить безопасный результат подключения. " +
            "Очистите текущий сеанс перед повтором."
    result is DesktopAutoConnectCoordinator.Result.Connected -> null
    result == DesktopAutoConnectCoordinator.Result.Cancelled -> null
    result is DesktopAutoConnectCoordinator.Result.Exhausted -> {
        "Не удалось подключиться: ${result.lastFailure}"
    }
    result is DesktopAutoConnectCoordinator.Result.Blocked ->
        result.message
    result == DesktopAutoConnectCoordinator.Result.AlreadyRunning ->
        "Auto-подключение уже выполняется."
    else -> "Не удалось подключиться."
}

internal fun DesktopAppState.cancelGfVpnStart(owner: DesktopEngineSwitch.Cancellation) {
    Thread({
        engineSwitch.cancelAttempt(owner) {
            cancelKaringHandover(DesktopEngineOption.GFVPN.name)
            cancelDesktopEngineOwner(DesktopEngineOption.GFVPN.name)
        }
    }, "ozero-gfvpn-cancel").apply { isDaemon = true }.start()
}

internal fun DesktopAppState.cancelEngineStart(engineId: String): Boolean {
    val attemptCancelled = engineSwitch.cancelAttempt(engineId)
    if (attemptCancelled == false) return false
    val handoverCancelled = cancelKaringHandover(engineId)
    val engineCancelled = cancelDesktopEngineOwner(engineId)
    return attemptCancelled == true || handoverCancelled || engineCancelled
}

private fun DesktopAppState.cancelDesktopEngineOwner(engineId: String): Boolean =
    when (engineId) {
        DesktopEngineOption.WARP.name -> cancelWarpConnect()
        DesktopEngineOption.FPTN.name ->
            cancelDesktopStarts(fptnConnection::cancelConnect, policyRuntime::cancelConnect)
        DesktopEngineOption.BYEDPI.name ->
            cancelDesktopStarts(policyRuntime::cancelConnect, byeDpiRuntime::cancelConnect)
        DesktopEngineOption.URNETWORK.name ->
            cancelDesktopStarts(policyRuntime::cancelConnect, urNetworkConnection::cancelConnect)
        DesktopEngineOption.SINGBOX.name ->
            cancelDesktopStarts(manualProxyOwner::cancelStart, policyRuntime::cancelConnect, connection::cancelConnect)
        else -> policyRuntime.cancelConnect()
    }

// A prepared egress and its policy can both still be starting. Always signal both owners.
internal fun cancelDesktopStarts(vararg cancel: () -> Boolean): Boolean {
    var accepted = false
    for (cancelStart in cancel) {
        if (cancelStart()) accepted = true
    }
    return accepted
}
