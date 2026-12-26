package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JOptionPane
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
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.resolveDesktopWarpProfile
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.KaringRestoreResult
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.core.desktopIdentityBoundHandoverSupported
import ru.ozero.desktop.vpn.core.cancelKaringHandover
import ru.ozero.desktop.vpn.core.desktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.finishKaringHandover
import ru.ozero.desktop.vpn.core.startWithKaringHandover

private suspend fun DesktopAppState.finishDesktopKaringHandover(success: Boolean, cleanupComplete: Boolean) {
    val restore = finishKaringHandover(success, cleanupComplete, karingHandover)
    if (restore == KaringRestoreResult.FAILED) {
        recordDesktopEvent(
            DesktopLogStore.Level.WARN, "Karing", "Не удалось восстановить подключение Karing.",
        )
    }
}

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
): DesktopRouteConflictPrompt? {
    if (!failure.cleanupComplete) return null
    val prompt = desktopRouteConflictPrompt(engineId, failure) ?: return null
    return prompt.copy(
        observedRoute = desktopObservedHandoverRoute(prompt.interfaceName, observed),
        observedRouteCount = observed?.size ?: 0,
    )
}

private const val HANDOVER_ROUTE_CHANGED = "VPN изменился или его маршрут не удалось определить. Повторите подключение."

private typealias RegisteredDesktopAttempt = (
    DesktopConnectProgress,
    String,
    Boolean,
    DesktopVpnRouteOwner?,
    Boolean,
    (DesktopEngineSwitch.Cancellation) -> Unit,
) -> CompletableFuture<DesktopEngineStartOutcome>

internal val DesktopAppState.startDesktopEngineAttempt: DesktopEngineAttemptStarter get() = { id, consent ->
    startRegisteredDesktopAttempt(id, consent, null, false) { }
}

private fun DesktopAppState.startRegisteredDesktopAttempt(
    engineId: String,
    consent: Boolean,
    route: DesktopVpnRouteOwner?,
    retry: Boolean,
    registered: (DesktopEngineSwitch.Cancellation) -> Unit,
): CompletableFuture<DesktopEngineStartOutcome> {
    val progress = DesktopConnectProgress(engineId, recordDesktopEvent, recordDesktopFailure)
    return progress.trace {
        prepareDesktopAttempt(progress, engineId, consent, route, retry, registered)
    }
}

private val DesktopAppState.prepareDesktopAttempt: RegisteredDesktopAttempt get() = attempt@{
        progress,
        engineId,
        consentHandover,
        confirmedOriginalRoute,
        retryEndpointFailures,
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
    val cancellation = engineSwitch.registerCancellation(engineId)
        ?: return@attempt CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
    val warpCancellation = AtomicBoolean(false).takeIf { engineId == DesktopEngineOption.WARP.name }
    if (warpCancellation != null && !warpFirstConnectCancellation.compareAndSet(null, warpCancellation)) {
        engineSwitch.releaseCancellation(cancellation)
        return@attempt CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
    }
    onRegistered(cancellation)
    cancelDesktopIpMetadataLookup()
    val metadataRequestGeneration = desktopIpMetadataRequestGeneration.get()
    val initialRoute = AtomicReference<Set<DesktopVpnRouteOwner>?>(null)
    coroutineScope.future {
        val routingFailure = desktopRoutingSetupFailure(engineId)
        if (routingFailure != null) {
            failedBeforeStart(routingFailure).await()
        } else {
            engineSwitch.connect(engineId, switchSessions, cancellation) {
                if (cancellation.isCancelled) return@connect DesktopEngineStartOutcome.Cancelled
                connectProgress = progress
                val expectedPolicyEngineId = desktopPolicyEngineIdForAttempt(engineId)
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
                            if (cancellation.isCancelled) return@connect DesktopEngineStartOutcome.Cancelled
                            registrationRequired = consentHandover
                        }
                        if (confirmedOriginalRoute != null &&
                            desktopConfirmedHandoverRoute(confirmedOriginalRoute, routesBeforeRegistration) == null
                        ) {
                            return@connect DesktopEngineStartOutcome.Failed(true, HANDOVER_ROUTE_CHANGED)
                        }
                        if (cancellation.isCancelled) return@connect DesktopEngineStartOutcome.Cancelled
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
                                        saveProfile = ::persistRegisteredWarpProfile,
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
                    if (latest?.id != warpProfileForAttempt?.id) return@connect DesktopEngineStartOutcome.Cancelled
                    latest
                } else {
                    null
                }
                if (cancellation.isCancelled) return@connect DesktopEngineStartOutcome.Cancelled
                var handoverSucceeded = false
                var handoverCleanupComplete = false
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
                    val confirmedRoute = confirmedOriginalRoute?.let { desktopConfirmedHandoverRoute(it, observed) }
                    val routeUnavailable = !systemVpn || confirmedRoute == null
                    val routeChangedDuringRegistration = registrationRequired && routesBeforeRegistration != observed
                    if (confirmedOriginalRoute != null &&
                        (routeUnavailable || routeChangedDuringRegistration)
                    ) {
                        return@connect DesktopEngineStartOutcome.Failed(true, HANDOVER_ROUTE_CHANGED)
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
                    var helperConsent = effectiveConsent &&
                        (
                            !systemVpn ||
                                !linuxRouteHandover ||
                                (linuxHandoverIdentity != null && identityCapablePath)
                            )
                    if (effectiveConsent) {
                        karingStartupSetupFailure(engineId)?.let {
                            return@connect DesktopEngineStartOutcome.Failed(true, it)
                        }
                    }
                    var cancelledWithoutStart = false
                    val started = startWithKaringHandover(
                        effectiveConsent,
                        systemVpn = systemVpn,
                        engineId = engineId,
                        handover = karingHandover,
                        expectedRoute = confirmedRoute?.copy(handoverManager = null)
                            ?: observed?.singleOrNull().takeIf { registrationRequired && effectiveConsent },
                        onHandoverReleased = {
                            helperConsent = false
                            val released = confirmedRoute ?: observed?.singleOrNull()
                            if (released != null) {
                                takeoverRoutes = takeoverRoutes - released.copy(handoverManager = null)
                            }
                        },
                        isCancelled = { cancellation.isCancelled },
                        retryCancelledWithoutStart = { cancelledWithoutStart },
                        validateBeforeHandover = {
                            karingStartupSetupFailure(engineId)
                                ?: expectedPolicyEngineId?.let { karingPolicySetupFailure(it) }
                        },
                        onRestoreFailed = {
                            recordDesktopEvent(
                                DesktopLogStore.Level.WARN, "Karing", "Не удалось восстановить подключение Karing.",
                            )
                        },
                    ) {
                        val start = if (cancellation.isCancelled) {
                            cancelledWithoutStart = true
                            null
                        } else {
                            progress.advance(DesktopConnectPhase.STARTING)
                            startIdleDesktopEngineAttempt(
                                engineId, helperConsent, currentWarpProfile, cancellation, linuxHandoverIdentity,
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
                    val finalized = finalizeDesktopPolicyStart(
                        runtime = policyRuntime,
                        expectedPolicyEngineId = expectedPolicyEngineId,
                        probe = policyProbe,
                        retryEndpointFailures = retryEndpointFailures,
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
                                    markPolicyRuntime = { policyRuntime.markVerified(session, result) },
                                    markWarp = warpConnection::markVerified,
                                    markFptn = fptnConnection::markVerified,
                                    markByeDpi = byeDpiRuntime::markVerified,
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
                            if (result != null || expectedPolicyEngineId == null) {
                                recordDesktopEvent(
                                    if (result is LinuxPolicyProbeResult.Unavailable) {
                                        DesktopLogStore.Level.WARN
                                    } else {
                                        DesktopLogStore.Level.INFO
                                    },
                                    engineId,
                                    when (result) {
                                        is LinuxPolicyProbeResult.Verified -> "Доступ в интернет проверен."
                                        is LinuxPolicyProbeResult.Unavailable -> result.message
                                        else -> if (engineId == DesktopEngineOption.WARP.name) {
                                            "WARP подключён; доступ в интернет пока не проверен."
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
                    handoverSucceeded = true
                    finalized
                } finally {
                    finishDesktopKaringHandover(handoverSucceeded, handoverCleanupComplete)
                }
            }
        }
    }.whenComplete { _, _ ->
        if (connectProgress === progress) connectProgress = null
        // Cancellation can happen before the coroutine starts. Release ownership on future completion.
        if (warpCancellation != null) warpFirstConnectCancellation.compareAndSet(warpCancellation, null)
        engineSwitch.releaseCancellation(cancellation)
    }.whenComplete { result, _ ->
        val failedOutcome = result as? DesktopEngineStartOutcome.Failed
        if (failedOutcome != null) {
            desktopObservedHandoverPrompt(engineId, failedOutcome, initialRoute.get())?.let {
                queueDesktopHandoverPrompt(cancellation, it)
            }
        }
    }
}

internal fun DesktopAppState.queueDesktopHandoverPrompt(
    owner: DesktopEngineSwitch.Cancellation,
    prompt: DesktopRouteConflictPrompt,
) {
    SwingUtilities.invokeLater {
        engineSwitch.ifLatestAttempt(owner) {
            handoverPrompt = prompt
            handoverRetryError = null
            handoverRetryInProgress = false
        }
    }
}

internal fun DesktopAppState.retryDesktopHandover(
    prompt: DesktopRouteConflictPrompt,
): CompletableFuture<DesktopEngineStartOutcome> =
    prompt.observedRoute?.takeIf { prompt.canAutomaticallyHandover }
        ?.let {
            startRegisteredDesktopAttempt(
                prompt.engineId, true, it.copy(handoverManager = prompt.handoverManager.wireValue), false,
            ) { }
        }
        ?: CompletableFuture.completedFuture(DesktopEngineStartOutcome.Failed(true, HANDOVER_ROUTE_CHANGED))

/** The user has disabled the conflicting VPN themselves; never request helper handover consent. */
internal fun DesktopAppState.retryDesktopManualHandover(
    prompt: DesktopRouteConflictPrompt,
): CompletableFuture<DesktopEngineStartOutcome> =
    startRegisteredDesktopAttempt(prompt.engineId, false, null, false) { }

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
    if (failure != null) return if (isStartCancellation(failure)) cancelled else failure.message ?: exceptionFallback
    return when (result) {
        DesktopEngineStartOutcome.Started -> null
        DesktopEngineStartOutcome.Cancelled -> cancelled
        DesktopEngineStartOutcome.Rejected -> rejected
        is DesktopEngineStartOutcome.Failed -> result.message
        null -> fallback
    }
}

internal val DesktopAppState.connectGfVpn: () -> Unit get() = {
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

internal fun DesktopAppState.acceptUrnetworkTerms(): Boolean {
    val updated = userPreferences.copy(urNetworkTermsAccepted = true)
    return runCatching { preferencesStore.save(updated) }
        .onSuccess { userPreferences = updated }
        .isSuccess
}

internal fun DesktopAppState.confirmManualEngineTerms(
    engineId: String?,
    userInitiated: Boolean = true,
    confirm: () -> Int = {
        JOptionPane.showConfirmDialog(
            null,
            "URnetwork использует отдельную учётную запись и сетевой runtime. Продолжая, вы принимаете условия URnetwork.",
            "Условия URnetwork",
            JOptionPane.OK_CANCEL_OPTION,
            JOptionPane.INFORMATION_MESSAGE,
        )
    },
): Boolean {
    if (engineId != DesktopEngineOption.URNETWORK.name || userPreferences.urNetworkTermsAccepted) return true
    if (!userInitiated) {
        // An unattended login must not open a blocking native modal or accept terms on the user's behalf.
        val message = "Автоподключение пропущено. Откройте Настройки → URnetwork и ознакомьтесь с условиями."
        profileError = message
        recordDesktopEvent(DesktopLogStore.Level.WARN, "URnetwork", message)
        return false
    }
    val answer = try {
        confirm()
    } catch (_: java.awt.HeadlessException) {
        profileError = "Не удалось показать условия URnetwork."
        return false
    }
    if (answer != JOptionPane.OK_OPTION) return false
    if (acceptUrnetworkTerms()) return true
    profileError = "Не удалось сохранить подтверждение условий URnetwork."
    return false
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
    val manualEngineId = userPreferences.manualEngineId
    val readiness = manualEngineId?.let { desktopEngineReadiness }
    if (shouldOpenEmptyGfVpnSetupFromHome(
            userInitiated = userInitiated,
            manualEngineId = manualEngineId,
            selectedTab = navigationState.selectedTabState.value,
            runtimeSupported = readiness?.gfVpnSupported == true,
            hasStartInput = readiness?.gfVpnConfigured == true,
        )
    ) {
        profileError = null
        navigationState.openHomeDestination(SettingsDestination.GfVpn)
        return@connectDesktopEngine
    }
    homeFailureCleanupComplete = false
    val setupMessage = manualEngineId?.let { readiness?.setupMessage(it) }
    if (setupMessage != null) {
        profileError = setupMessage
        recordDesktopEvent(
            DesktopLogStore.Level.WARN,
            desktopEngineLogLabel(manualEngineId),
            "connect_blocked reason=engine_not_configured engine=$manualEngineId; $setupMessage",
        )
        return@connectDesktopEngine
    }
    if (manualEngineId == DesktopEngineOption.WARP.name) {
        windowsWarpRoutingFailure(manualEngineId, selectedWarpProfile)?.let { failure ->
            profileError = failure
            recordDesktopEvent(
                DesktopLogStore.Level.WARN,
                desktopEngineLogLabel(manualEngineId),
                "connect_blocked reason=unsupported_warp_routing engine=$manualEngineId; $failure",
            )
            return@connectDesktopEngine
        }
    }
    if (!confirmManualEngineTerms(manualEngineId, userInitiated)) return@connectDesktopEngine
    val priority = manualEngineId?.let(::listOf) ?: userPreferences.engineAutoPriority
    val owner = AtomicReference<DesktopEngineSwitch.Cancellation?>()
    autoConnectPending = true
    profileError = null
    autoConnectCoordinator.connect(
        priority = priority,
        eligible = { candidate ->
            desktopEngineAvailable(candidate) &&
                !(
                    candidate == DesktopEngineOption.WARP.name &&
                        System.getProperty("os.name").startsWith("Windows", ignoreCase = true) &&
                        !isWindowsStandaloneWarpConfig(routingEditor.config)
                    ) &&
                (candidate != DesktopEngineOption.URNETWORK.name || userPreferences.urNetworkTermsAccepted)
        },
        allowFallback = manualEngineId == null,
        noEligibleEngineMessage = DesktopAutoConnectCoordinator.noEligibleEngineMessage(
            priority = priority,
            manualEngineId = manualEngineId,
            warpCanConnect = warpRuntimeSupport.canConnect,
            warpUnavailableReason = warpRuntimeSupport.connectionUnavailableReason,
        ),
        start = { engineId ->
            owner.set(null)
            // The Connect click starts preflight only. Handover consent is granted
            // by the identity-checked conflict dialog's explicit retry action.
            startRegisteredDesktopAttempt(engineId, false, null, manualEngineId == null, owner::set)
        },
        cancelEngine = { engineId ->
            owner.get()?.takeIf { it.engineId == engineId }?.let { token ->
                engineSwitch.cancelAttempt(token) {
                    cancelKaringHandover(engineId)
                    cancelDesktopEngineOwner(engineId)
                }
            } == true
        },
    ).whenComplete { result, failure ->
        SwingUtilities.invokeLater {
            finishDesktopConnect(result, failure, manualEngineId, priority)
        }
    }
}

internal fun DesktopAppState.finishDesktopConnect(
    result: DesktopAutoConnectCoordinator.Result?,
    failure: Throwable?,
    manualEngineId: String?,
    priority: List<String>,
) {
    autoConnectPending = false
    val component = desktopEngineLogLabel(manualEngineId)
    if (isStartCancellation(failure) || result == DesktopAutoConnectCoordinator.Result.Cancelled) {
        recordDesktopEvent(DesktopLogStore.Level.INFO, component, "connect phase=SELECTION outcome=cancelled")
    } else if (failure != null) {
        recordDesktopFailure(component, "connect phase=SELECTION outcome=failed code=SELECTION_FAILED", failure)
    }
    homeFailureCleanupComplete = failure == null &&
        (result as? DesktopAutoConnectCoordinator.Result.Exhausted)?.cleanupComplete == true
    if (resumeQueuedHomeSwitch(result, failure)) return
    homeSwitchSelection = null
    profileError = autoConnectFeedback(
        result,
        failure,
        manualEngineId,
        priority,
        userPreferences.urNetworkTermsAccepted,
        desktopEngineSupported,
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
    manualEngineId: String?,
    priority: List<String>,
    termsAccepted: Boolean,
    desktopEngineSupported: (String) -> Boolean,
): String? = when {
    failure != null ->
        "Не удалось получить безопасный результат подключения. " +
            "Очистите текущий сеанс перед повтором."
    result is DesktopAutoConnectCoordinator.Result.Connected -> null
    result == DesktopAutoConnectCoordinator.Result.Cancelled -> null
    result is DesktopAutoConnectCoordinator.Result.Exhausted -> {
        val message = "Не удалось подключиться: ${result.lastFailure}"
        val alternative = DesktopEngineOption.URNETWORK.name
        val shouldOfferUrnetwork = manualEngineId == null &&
            alternative in priority &&
            desktopEngineSupported(alternative) &&
            !termsAccepted
        if (shouldOfferUrnetwork) {
            "$message Для попытки через URnetwork откройте Настройки → URnetwork " +
                "и ознакомьтесь с условиями."
        } else {
            message
        }
    }
    result is DesktopAutoConnectCoordinator.Result.Blocked ->
        result.message
    result == DesktopAutoConnectCoordinator.Result.AlreadyRunning ->
        "Auto-подключение уже выполняется."
    else -> "Не удалось подключиться."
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
            cancelDesktopStarts(policyRuntime::cancelConnect, connection::cancelConnect)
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
