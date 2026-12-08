package ru.ozero.desktop.engines.byedpi

import java.util.concurrent.CompletableFuture
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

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
    return CompletableFuture.supplyAsync {
        try {
            when (connectRuntime("byedpi", config, bypassLan, ipv6Enabled)) {
                DesktopVpnController.State.ACTIVE_UNVERIFIED,
                DesktopVpnController.State.VERIFIED -> DesktopEngineStartOutcome.Started
                DesktopVpnController.State.STOPPED -> DesktopEngineStartOutcome.Cancelled
                else -> DesktopEngineStartOutcome.Failed(
                    cleanupComplete = startupCleanupComplete(),
                    message = failure()?.message ?: "Не удалось запустить ByeDPI.",
                )
            }
        } catch (runtimeFailure: Throwable) {
            val cleanupComplete = startupCleanupComplete()
            DesktopEngineStartOutcome.Failed(
                cleanupComplete = cleanupComplete,
                message = if (cleanupComplete) {
                    runtimeFailure.message ?: "Не удалось запустить ByeDPI."
                } else {
                    failure()?.message ?: runtimeFailure.message ?: "Не удалось запустить ByeDPI."
                },
            )
        }
    }
}
