package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ru.ozero.desktop.engines.singbox.ProtectedAutoStart
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.cancelKaringHandover

internal val DesktopAppState.startDesktopEngine: (String) -> CompletableFuture<DesktopEngineStartOutcome> get() = {
    startDesktopEngineAttempt(it, false)
}

internal val DesktopAppState.connectGfVpn: () -> Unit get() = connect@{
    if (gfVpnOperationPending || gfVpnBusy || gfVpnAutoRefreshPending) return@connect
    gfVpnError = null
    startDesktopEngine(DesktopEngineOption.GFVPN.name).whenComplete { result, failure ->
        SwingUtilities.invokeLater {
            val reason = engineStartError(result, failure, "desktop_engine_gfvpn_connect")
            if (reason == null) gfVpnError = null else gfVpnErrorMessage.setResource(gfVpnStartResource(reason))
            proxyConnectionSnapshot = policyRuntime.snapshot()
        }
    }
}

private fun DesktopAppState.startPanelEngine(
    engine: DesktopEngineOption,
    feedback: DesktopLocalizedMessageState,
    fallback: String,
    update: () -> Unit,
) {
    val owner = AtomicReference<DesktopEngineSwitch.Cancellation>()
    startRegisteredDesktopAttempt(
        engine.name, false, null, DesktopSelection(), owner::set,
    ).whenComplete { result, failure ->
        val stopping = owner.get()?.state == DesktopEngineSwitch.ConnectionLifecycleState.STOPPING
        SwingUtilities.invokeLater {
            update()
            val unavailable = byeDpiCapabilities.reason.takeIf {
                engine == DesktopEngineOption.BYEDPI && !byeDpiCapabilities.availableForFullTunnel
            }
            feedback.showEngineStartup(result, failure, fallback, stopping, unavailable)
        }
    }
}

internal val DesktopAppState.connectByeDpi: () -> Unit get() = {
    byeDpiFailure = null
    byeDpiOperationPending = true
    try {
        startPanelEngine(DesktopEngineOption.BYEDPI, byeDpiFailureMessage, "diagnostic_byedpi") {
            byeDpiOperationPending = false
            byeDpiState = if (DesktopEngineSessionVerifier.isPolicyByeDpiEngine(proxyConnectionSnapshot.engineId)) {
                proxyConnectionSnapshot.state
            } else {
                byeDpiRuntime.state
            }
        }
    } catch (failure: Exception) {
        byeDpiOperationPending = false
        throw failure
    }
}

internal val DesktopAppState.connectFptn: () -> Unit get() = {
    fptnConnectionError = null
    startPanelEngine(DesktopEngineOption.FPTN, fptnConnectionErrorMessage, "diagnostic_fptn") {
        fptnSnapshot = fptnConnection.snapshot()
    }
}

internal val DesktopAppState.connectDesktopEngine: () -> Unit get() = desktopConnectAction(userInitiated = true)

internal val DesktopAppState.autoConnectDesktopEngine: () -> Unit get() = desktopConnectAction(userInitiated = false)

private fun DesktopAppState.desktopConnectAction(
    userInitiated: Boolean,
): () -> Unit = connectDesktopEngine@{
    if (desktopBackupRestoring || autoConnectPending || autoConnectCoordinator.isClosing) return@connectDesktopEngine
    if (desktopProbeBlocksConnection) {
        profileErrorMessage.setStartup(DesktopStartupNotice.reason(desktopProbeBusyMessage))
        return@connectDesktopEngine
    }
    val order = DesktopConnectionOrder.initial(userPreferences)
    val manualEngineId = order.manualEngineId
    val readiness = manualEngineId?.let { desktopEngineReadiness }
    homeFailureCleanupComplete = false
    homeCancelledAttempt = false
    val setupMessage = manualEngineId?.let { readiness?.setupMessage(it) }
    if (setupMessage != null) {
        profileErrorMessage.setStartup(DesktopStartupNotice.reason(setupMessage))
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
            profileErrorMessage.setStartup(DesktopStartupNotice.reason(failure))
            recordDesktopEvent(
                DesktopLogStore.Level.WARN,
                desktopEngineLogLabel(manualEngineId),
                "connect_blocked reason=unsupported_warp_routing engine=$manualEngineId run=$desktopConnectionRunId; " +
                    failure,
            )
            return@connectDesktopEngine
        }
    }
    startDesktopSelection(order, allowVerifiedKaring = userInitiated && manualEngineId != null)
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
        start = { recovery -> startDesktopSelection(DesktopConnectionOrder.resume(recovery)) },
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

internal fun DesktopAppState.startDesktopSelection(
    order: DesktopConnectionOrder,
    retryPrompt: DesktopRouteConflictPrompt? = null,
    confirmedRoute: DesktopVpnRouteOwner? = null,
    retryOperaGuard: OperaAttemptGuard? = null,
    retryControl: DesktopHandoverRetryControl? = null,
    allowVerifiedKaring: Boolean = false,
    onCoordinatorAttempt: (CompletableFuture<DesktopAutoConnectCoordinator.Result>) -> Unit = {},
): CompletableFuture<DesktopAutoConnectCoordinator.Result> {
    val priority = order.priority
    val manualEngineId = order.manualEngineId
    val recovery = order.recovery
    autoContinuation.set(null)
    val pass = recovery?.previous?.pass ?: DesktopAutoPass(priority)
    val operaGuard = retryOperaGuard ?: captureOperaAttempt()
    val selection = prepareDesktopSelection(order, retryPrompt, operaGuard, allowVerifiedKaring)
    val owner = AtomicReference<DesktopEngineSwitch.Cancellation?>()
    val autoHistorySelection = lazy {
        autoHistory.selection(physicalNetwork(), priority)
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
        allowFallback = order.allowFallback,
        selectionCurrent = {
            selection.current() &&
                autoHistorySelection.value.isCurrent() &&
                autoHistorySelection.value.sameNetwork(physicalNetwork())
        },
        retainStaleFailure = { engine, failure ->
            retainManualOperaInputFailure(manualEngineId, engine, failure)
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

private fun DesktopAppState.prepareDesktopSelection(
    order: DesktopConnectionOrder,
    retryPrompt: DesktopRouteConflictPrompt?,
    operaGuard: OperaAttemptGuard,
    allowVerifiedKaring: Boolean,
): DesktopSelection {
    val expectedPriority = userPreferences.engineAutoPriority.toList()
    val configurationRevision = autoHistory.revision()
    val selectionCurrent = {
        desktopSelectionCurrent(configurationRevision, order.recovery, order.manualEngineId, expectedPriority)
    }
    return DesktopSelection(
        order.priority.takeIf { order.manualEngineId == null },
        retryPrompt != null || order.recovery != null,
        order.retryGuard,
        operaGuard,
        allowVerifiedKaring, selectionCurrent, order.recovery,
    )
}

private fun DesktopAppState.retainManualOperaInputFailure(
    manualEngineId: String?,
    engine: String,
    failure: DesktopEngineStartOutcome.Failed,
): Boolean = manualEngineId == "OPERA" &&
    engine == manualEngineId &&
    userPreferences.effectiveManualEngineId() == manualEngineId &&
    failure.reason == DesktopEngineStartOutcome.FailureReason.INPUT_CHANGED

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
    profileErrorMessage.setStartup(
        autoConnectFeedback(result, failure, policyRuntime.currentPolicySession?.ipv4Only == true),
    )
    profileError?.let { message ->
        recordDesktopEvent(DesktopLogStore.Level.WARN, component, startupLogMessage(result, message))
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
