package ru.ozero.desktop

import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopGfVpnStartFailure
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshResult
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal data class GfVpnAttemptInputs(
    val settings: GfVpnV2Settings,
    val ipv6Enabled: Boolean,
    val bypassLan: Boolean,
)

internal fun DesktopAppState.gfVpnAttemptInputs() = GfVpnAttemptInputs(
    gfVpnSettings,
    userPreferences.ipv6Enabled,
    userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
)

internal fun DesktopAppState.gfVpnAttemptInputsChanged(owner: DesktopEngineSwitch.Cancellation): Boolean =
    gfVpnStartOwner === owner && (desktopBackupRestoring || gfVpnStartInputs != gfVpnAttemptInputs())

/** The cancellation lock serializes the final check with registration of the policy start. */
internal fun <T> prepareGfVpnStart(
    attempt: DesktopEngineSwitch.Cancellation,
    prepare: () -> Result<T>,
    start: (T) -> CompletableFuture<DesktopEngineStartOutcome>,
    failure: (Throwable) -> CompletableFuture<DesktopEngineStartOutcome>,
): CompletableFuture<DesktopEngineStartOutcome> = CompletableFuture.supplyAsync({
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
}, DesktopIoExecutors.executor).thenCompose { result ->
    attempt.whileActive { result.fold(start, failure) }
        ?: CompletableFuture.completedFuture(cleanedStartupCancellation(attempt))
}

internal fun DesktopAppState.startGfVpnEngine(
    consentHandover: Boolean,
    cancellation: DesktopEngineSwitch.Cancellation? = null,
    handoverRoute: DesktopVpnRouteOwner? = null,
): CompletableFuture<DesktopEngineStartOutcome> {
    desktopRoutingSetupFailure(DesktopEngineOption.GFVPN.name)?.let { return failedBeforeStart(it) }
    val inputs = if (cancellation != null && gfVpnStartOwner === cancellation) {
        gfVpnStartInputs ?: gfVpnAttemptInputs()
    } else {
        gfVpnAttemptInputs()
    }
    if (desktopBackupRestoring || gfVpnAttemptInputs() != inputs) {
        return failedBeforeStart("Настройки gfVPN изменились. Повторите подключение.")
    }
    val settings = inputs.settings
    val ipv6Enabled = inputs.ipv6Enabled
    val bypassLan = inputs.bypassLan
    val attempt = cancellation ?: DesktopEngineSwitch.Cancellation(DesktopEngineOption.GFVPN.name)
    val startGeneration = gfVpnStartGeneration.get()
    val preloaded = gfVpnPreHandoverRefresh.takeIf { cancellation != null && gfVpnStartOwner === cancellation }
    val publishRefresh: (GfVpnRefreshResult) -> Unit = { initial ->
        SwingUtilities.invokeLater {
            if (!attempt.isCancelled && gfVpnStartGeneration.get() == startGeneration) {
                cacheInitialGfVpnRefresh(settings, initial, ipv6Enabled)
            }
        }
    }
    return prepareGfVpnStart(
        attempt = attempt,
        prepare = { gfVpnController.prepareStart(settings, ipv6Enabled, preloaded) },
        start = start@{ plan ->
            if (desktopBackupRestoring || gfVpnAttemptInputs() != inputs) {
                return@start failedBeforeStart("Настройки gfVPN изменились. Повторите подключение.")
            }
            // Initial subscription loading is already authorized by the chosen
            // engine start. Persist usable results for the next connection on
            // the same guarded EDT path as an ordinary user refresh.
            plan.initialRefresh?.let(publishRefresh)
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
                        handoverIdentity = handoverRoute?.let(::desktopLinuxHandoverIdentity),
                        cancellation = attempt,
                    )
                },
                onFailure = { failedBeforeStart("Не удалось подготовить runtime gfVPN.") },
            )
        },
        failure = { failure ->
            // A failed first load has already been requested by the user. Record its attempt
            // and retained cache so the background scheduler can retry without another click.
            (failure as? DesktopGfVpnStartFailure)?.initialRefresh?.let(publishRefresh)
            failedBeforeStart(failure.message ?: DesktopGfVpnController.MISSING_NODES_MESSAGE)
        },
    )
}
