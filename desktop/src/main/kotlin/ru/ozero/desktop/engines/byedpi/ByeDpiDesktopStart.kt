package ru.ozero.desktop.engines.byedpi

import java.util.concurrent.CompletableFuture
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal fun startStandaloneByeDpi(
    capabilities: ByeDpiDesktopCapabilities,
    settings: DesktopByeDpiSettings,
    bypassLan: Boolean,
    connectRuntime: (String, String, Boolean) -> DesktopVpnController.State,
    startupCleanupComplete: () -> Boolean,
    failure: () -> Throwable?,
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
            when (connectRuntime("byedpi", config, bypassLan)) {
                DesktopVpnController.State.ACTIVE_UNVERIFIED -> DesktopEngineStartOutcome.Started
                DesktopVpnController.State.STOPPED -> DesktopEngineStartOutcome.Cancelled
                else -> DesktopEngineStartOutcome.Failed(
                    cleanupComplete = startupCleanupComplete(),
                    message = failure()?.message ?: "Не удалось запустить ByeDPI.",
                )
            }
        } catch (failure: Throwable) {
            DesktopEngineStartOutcome.Failed(
                cleanupComplete = startupCleanupComplete(),
                message = failure.message ?: "Не удалось запустить ByeDPI.",
            )
        }
    }
}
