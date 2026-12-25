package ru.ozero.desktop.engines.byedpi

import java.util.concurrent.CompletableFuture
import ru.ozero.desktop.DesktopIoExecutors
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails

internal fun shouldUseByeDpiSingboxChain(profileConfigured: Boolean, chainEnabled: Boolean): Boolean =
    profileConfigured && chainEnabled

internal fun startStandaloneByeDpi(
    capabilities: ByeDpiDesktopCapabilities,
    settings: DesktopByeDpiSettings,
    bypassLan: Boolean,
    connectRuntime: (String, String, Boolean, Boolean) -> DesktopVpnController.State,
    startupCleanupComplete: () -> Boolean,
    failure: () -> Throwable?,
    ipv6Enabled: Boolean = true,
): CompletableFuture<DesktopEngineStartOutcome> {
    if (!capabilities.availableForFullTunnel) {
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(true, capabilities.reason),
        )
    }

    val config = runCatching { settings.runtimeConfig() }.getOrElse {
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(true, "Параметры ByeDPI некорректны."),
        )
    }
    return CompletableFuture.supplyAsync({
        try {
            when (connectRuntime("byedpi", config, bypassLan, ipv6Enabled)) {
                DesktopVpnController.State.ACTIVE_UNVERIFIED,
                DesktopVpnController.State.VERIFIED -> DesktopEngineStartOutcome.Started
                DesktopVpnController.State.STOPPED -> DesktopEngineStartOutcome.Cancelled
                else -> {
                    val cause = failure()
                    failedByeDpiStart(
                        startupCleanupComplete(),
                        cause?.message ?: "Не удалось запустить ByeDPI.",
                        cause,
                    )
                }
            }
        } catch (runtimeFailure: Throwable) {
            val cleanupComplete = startupCleanupComplete()
            val retainedFailure = failure()
            failedByeDpiStart(
                cleanupComplete,
                if (cleanupComplete) {
                    runtimeFailure.message ?: "Не удалось запустить ByeDPI."
                } else {
                    retainedFailure?.message ?: runtimeFailure.message ?: "Не удалось запустить ByeDPI."
                },
                runtimeFailure.takeIf { linuxHelperFailureDetails(it) != null } ?: retainedFailure,
            )
        }
    }, DesktopIoExecutors.executor)
}

private fun failedByeDpiStart(
    cleanupComplete: Boolean,
    message: String,
    cause: Throwable?,
): DesktopEngineStartOutcome.Failed {
    val details = linuxHelperFailureDetails(cause)
    return DesktopEngineStartOutcome.Failed(
        cleanupComplete = cleanupComplete,
        message = message,
        errorCode = details?.errorCode,
        conflictInterface = details?.conflictInterface,
        conflictOwner = details?.conflictOwner,
        handoverManager = details?.handoverManager,
    )
}
