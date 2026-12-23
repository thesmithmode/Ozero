package ru.ozero.desktop

import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

/** The cancellation lock serializes the final check with registration of the policy start. */
internal fun <T> prepareGfVpnStart(
    attempt: DesktopEngineSwitch.Cancellation,
    prepare: () -> Result<T>,
    start: (T) -> CompletableFuture<DesktopEngineStartOutcome>,
    failure: (Throwable) -> CompletableFuture<DesktopEngineStartOutcome>,
): CompletableFuture<DesktopEngineStartOutcome> = CompletableFuture.supplyAsync {
    val worker = Thread.currentThread()
    if (!attempt.onCancel { worker.interrupt() }) {
        Result.failure<T>(CancellationException("gfVPN start cancelled"))
    } else {
        try {
            prepare()
        } finally {
            attempt.clearCancelCallback()
        }
    }
}.thenCompose { result ->
    attempt.whileActive { result.fold(start, failure) }
        ?: CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
}

internal fun DesktopAppState.startGfVpnEngine(
    consentHandover: Boolean,
    cancellation: DesktopEngineSwitch.Cancellation? = null,
): CompletableFuture<DesktopEngineStartOutcome> {
    desktopRoutingSetupFailure(DesktopEngineOption.GFVPN.name)?.let { return failedBeforeStart(it) }
    val settings = gfVpnSettings
    val ipv6Enabled = userPreferences.ipv6Enabled
    val bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN
    val attempt = cancellation ?: DesktopEngineSwitch.Cancellation(DesktopEngineOption.GFVPN.name)
    return prepareGfVpnStart(
        attempt = attempt,
        prepare = { gfVpnController.prepareStart(settings, ipv6Enabled) },
        start = { plan ->
            // Initial subscription loading is already authorized by the chosen
            // engine start. Persist usable results for the next connection on
            // the same guarded EDT path as an ordinary user refresh.
            plan.initialRefresh?.let { initial ->
                SwingUtilities.invokeLater {
                    if (!attempt.isCancelled) cacheInitialGfVpnRefresh(settings, initial, ipv6Enabled)
                }
            }
            runCatching { plan.engine }.fold(
                onSuccess = { engine ->
                    connectPolicyProxyEngine(
                        engine,
                        plan.configJson,
                        plan.upstreamHosts,
                        bypassLan,
                        GFVPN_ENGINE_ID,
                        consentHandover,
                        ipv6Enabled,
                    )
                },
                onFailure = { failedBeforeStart("Не удалось подготовить runtime gfVPN.") },
            )
        },
        failure = { failedBeforeStart(it.message ?: DesktopGfVpnController.MISSING_NODES_MESSAGE) },
    )
}
