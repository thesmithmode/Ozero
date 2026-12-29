package ru.ozero.desktop

import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.desktopRouteConflictPrompt

internal fun desktopHandoverCleanupComplete(
    outcome: DesktopEngineStartOutcome,
    ownedCleanupComplete: Boolean,
): Boolean =
    (outcome as? DesktopEngineStartOutcome.Failed)?.cleanupComplete == true ||
        (outcome == DesktopEngineStartOutcome.Cancelled && ownedCleanupComplete)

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
