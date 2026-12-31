package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.cancelKaringHandover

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
    val order = DesktopConnectionOrder(priority, retryGuard = guard)
    return startDesktopSelection(order, prompt, confirmedRoute, operaGuard, control) { attempt ->
        control?.bind { autoConnectCoordinator.cancel(attempt) }
    }.thenApply(::handoverStartOutcome)
}

private fun handoverStartOutcome(result: DesktopAutoConnectCoordinator.Result): DesktopEngineStartOutcome =
    when (result) {
        is DesktopAutoConnectCoordinator.Result.Connected -> DesktopEngineStartOutcome.Started
        is DesktopAutoConnectCoordinator.Result.Exhausted ->
            DesktopEngineStartOutcome.Failed(result.cleanupComplete, result.lastFailure)
        is DesktopAutoConnectCoordinator.Result.Blocked -> DesktopEngineStartOutcome.Failed(false, result.message)
        DesktopAutoConnectCoordinator.Result.Cancelled -> DesktopEngineStartOutcome.Cancelled
        DesktopAutoConnectCoordinator.Result.AlreadyRunning -> DesktopEngineStartOutcome.Rejected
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
