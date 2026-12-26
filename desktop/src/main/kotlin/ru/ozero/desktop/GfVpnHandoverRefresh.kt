package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.desktop.engines.gfvpn.GfVpnPublicSource
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshResult
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal fun GfVpnV2Settings.needsCyberportalHandoverRefresh(): Boolean =
    lastRefreshMs == 0L &&
        cachedLinks.isEmpty() &&
        manualLinks.isBlank() &&
        backendSpec.isBlank() &&
        backendApiKey.isEmpty() &&
        subscriptionUrls.isNotEmpty() &&
        subscriptionUrls.all(GfVpnPublicSource::isCyberportalPackUrl)

/** Refresh only the explicitly chosen first-use packs while the confirmed previous VPN is still active. */
internal suspend fun DesktopAppState.prepareGfVpnHandoverRefresh(
    owner: DesktopEngineSwitch.Cancellation,
): DesktopEngineStartOutcome? {
    val inputs = gfVpnStartInputs ?: return DesktopEngineStartOutcome.Cancelled
    if (!inputs.settings.needsCyberportalHandoverRefresh()) return null
    if (owner.isCancelled || gfVpnAttemptInputsChanged(owner)) return DesktopEngineStartOutcome.Cancelled
    val result = CompletableFuture<Result<GfVpnRefreshResult?>>()
    val worker = Thread({
        val thread = Thread.currentThread()
        if (!owner.onCancel { thread.interrupt() }) {
            result.complete(Result.failure(java.util.concurrent.CancellationException()))
        } else {
            val refresh = try {
                gfVpnController.initialCyberportalRefresh(inputs.settings, inputs.ipv6Enabled)
            } finally {
                owner.clearCancelCallback()
            }
            result.complete(refresh)
        }
    }, "ozero-gfvpn-handover-refresh").apply { isDaemon = true }
    worker.start()
    val completed = try {
        withContext(Dispatchers.IO) { withTimeoutOrNull(20_000) { result.await() } }
    } finally {
        if (!result.isDone || result.isCancelled) worker.interrupt()
    }
    if (owner.isCancelled) return DesktopEngineStartOutcome.Cancelled
    val refresh = completed?.getOrNull()
        ?: return DesktopEngineStartOutcome.Failed(true, "Не удалось загрузить выбранные пакеты Cyberportal.")
    return withContext(Dispatchers.Main) {
        when {
            owner.isCancelled || gfVpnStartOwner !== owner || gfVpnAttemptInputsChanged(owner) ->
                DesktopEngineStartOutcome.Cancelled
            !cacheInitialGfVpnRefresh(inputs.settings, refresh, inputs.ipv6Enabled) ->
                DesktopEngineStartOutcome.Failed(true, "Не удалось сохранить выбранные пакеты Cyberportal.")
            else -> {
                gfVpnStartInputs = gfVpnAttemptInputs()
                gfVpnPreHandoverRefresh = refresh
                gfVpnAutoRefreshError = refresh.errors.takeIf { it.isNotEmpty() }?.joinToString("; ")
                null
            }
        }
    }
}
