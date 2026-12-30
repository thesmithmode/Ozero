package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.singbox.DesktopSingboxAutomaticTarget
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal fun DesktopAppState.automaticXhttpPreflightPlan() = singboxAutomaticPlan(order = { candidates, _ ->
    candidates.sortedBy { if (it.second.importedXhttpJson != null) 0 else 1 }
})

internal fun DesktopAppState.automaticCompatibleSingboxPlan(
    order: ru.ozero.desktop.engines.singbox.DesktopSingboxCandidateOrder?,
    runtime: () -> GfVpnV2Runtime,
    nativeOnly: Boolean = false,
) = singboxAutomaticPlan(order) { profile ->
    if (profile.importedXhttpJson == null) {
        true
    } else if (
        nativeOnly || userPreferences.desktopProxyChainEnabled || userPreferences.singboxChainProfileIds.isNotEmpty()
    ) {
        false
    } else {
        runCatching {
            validateImportedXhttpPreflight(checkNotNull(profile.importedXhttpBean()), runtime())
        }.isSuccess
    }
}

internal fun DesktopAppState.automaticXhttpSetupFailure(runtime: () -> GfVpnV2Runtime): String? =
    if (automaticCompatibleSingboxPlan(null, runtime).isSuccess) null else importedXhttpStartupFailure()

internal fun DesktopAppState.startAutomaticSingboxTargets(
    targets: List<DesktopSingboxAutomaticTarget>,
    consentHandover: Boolean,
    handoverRoute: DesktopVpnRouteOwner?,
    cancellation: DesktopEngineSwitch.Cancellation?,
    selectionCurrent: () -> Boolean,
): CompletableFuture<DesktopEngineStartOutcome> {
    val protected = cancellation?.protectedAutoStart != null
    return startSingboxAutomaticCandidates(targets, { cancellation?.isCancelled == true }, { !protected }) { target ->
        startOwnedSingboxCandidate(cancellation) {
            startAutomaticSingboxTarget(
                target, protected, consentHandover, handoverRoute, cancellation, selectionCurrent,
            )
        }
    }
}

internal fun startOwnedSingboxCandidate(
    cancellation: DesktopEngineSwitch.Cancellation?,
    start: () -> CompletableFuture<DesktopEngineStartOutcome>,
): CompletableFuture<DesktopEngineStartOutcome> = if (cancellation == null) {
    start()
} else {
    cancellation.whileActive(start) ?: CompletableFuture.completedFuture(cleanedStartupCancellation(cancellation))
}

private fun DesktopAppState.startAutomaticSingboxTarget(
    target: DesktopSingboxAutomaticTarget,
    protected: Boolean,
    consentHandover: Boolean,
    handoverRoute: DesktopVpnRouteOwner?,
    cancellation: DesktopEngineSwitch.Cancellation?,
    selectionCurrent: () -> Boolean,
): CompletableFuture<DesktopEngineStartOutcome> =
    if (!selectionCurrent()) {
        CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(
                true, DesktopStrings.getExact("desktop_start_session_changed", "ru"),
                reason = DesktopEngineStartOutcome.FailureReason.INPUT_CHANGED,
            ),
        )
    } else {
        when (target) {
            is DesktopSingboxAutomaticTarget.Native -> {
                val profile = if (protected) {
                    resolveConfiguredSingbox(attempt = cancellation).getOrNull()
                } else {
                    target.profile
                }
                if (profile == null) {
                    failedBeforeStart(importedXhttpStartupFailure())
                } else {
                    startSingboxProfile(profile, consentHandover, handoverRoute, cancellation)
                }
            }
            is DesktopSingboxAutomaticTarget.Xhttp -> {
                val bean = if (protected) {
                    null
                } else {
                    runCatching {
                        checkNotNull(target.profile.importedXhttpBean()).also {
                            validateImportedXhttpPreflight(it, GfVpnV2Runtime.bundled())
                        }
                    }.getOrNull()
                }
                if (bean == null) {
                    failedBeforeStart(importedXhttpStartupFailure())
                } else {
                    startImportedXhttp(bean, consentHandover, handoverRoute, cancellation, true, selectionCurrent)
                }
            }
        }
    }

/** A new target is safe only after the previous target confirms that it released its resources. */
internal fun <T> startSingboxAutomaticCandidates(
    candidates: List<T>,
    cancelled: () -> Boolean,
    mayRetry: () -> Boolean = { true },
    start: (T) -> CompletableFuture<DesktopEngineStartOutcome>,
): CompletableFuture<DesktopEngineStartOutcome> {
    fun attempt(index: Int): CompletableFuture<DesktopEngineStartOutcome> {
        if (cancelled()) return CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
        val started = try {
            start(candidates[index])
        } catch (_: Throwable) {
            return CompletableFuture.completedFuture(
                DesktopEngineStartOutcome.Failed(false, importedXhttpStartupFailure()),
            )
        }
        return started.handle { result, failure ->
            if (failure != null) DesktopEngineStartOutcome.Failed(false, importedXhttpStartupFailure()) else result
        }.thenCompose { result ->
            when {
                result is DesktopEngineStartOutcome.Failed && !result.cleanupComplete ->
                    CompletableFuture.completedFuture(result)
                cancelled() -> CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
                result is DesktopEngineStartOutcome.Failed &&
                    DesktopAutoConnectCoordinator.isRetryableFailure(result) &&
                    result.reason == null &&
                    mayRetry() &&
                    index + 1 < candidates.size -> attempt(index + 1)
                else -> CompletableFuture.completedFuture(result)
            }
        }
    }
    require(candidates.isNotEmpty())
    return attempt(0)
}
