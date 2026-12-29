package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import java.io.File
import java.nio.charset.CharacterCodingException
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.engines.fptn.FptnDesktopTokenParser
import ru.ozero.desktop.engines.fptn.FptnTokenParseResult
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshResult
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.gfvpn.configuredGfVpnSources
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.DesktopPolicyEnginePlan
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.engines.singbox.DesktopProxyTargetAvailability
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DEFAULT_FPTN_SNI_DOMAIN
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopFptnSniSettings
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.settings.FptnSniSaveError
import ru.ozero.desktop.settings.canSelectFptnServer
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutingConfigInspector
import ru.ozero.enginefptn.FptnBypassMethod

private fun DesktopAppState.fptnSettingsChangeBlocked(): Boolean =
    desktopBackupBusy ||
        preferenceGenerationBlocked ||
        proxyConnectionSnapshot.sharedPolicyOwns("fptn") ||
        listOf(fptnSnapshot, fptnConnection.snapshot()).any {
            !canSelectFptnServer(it.state, it.operationPending)
        }

private fun DesktopAppState.fptnTokenChangeAllowed(): Boolean {
    val blocked = fptnSettingsChangeBlocked()
    if (blocked) fptnImportErrorMessage.setResource("desktop_engine_fptn_busy_token")
    return !blocked
}

internal fun DesktopAppState.saveFptnTokenText(raw: String): Boolean {
    if (!fptnTokenChangeAllowed()) return false
    if (raw.length > MAX_FPTN_TOKEN_BYTES || raw.toByteArray().size > MAX_FPTN_TOKEN_BYTES) {
        fptnImportErrorMessage.setResource("desktop_engine_fptn_size")
        return false
    }
    try {
        when (FptnDesktopTokenParser.parse(raw.trim())) {
            is FptnTokenParseResult.Parsed -> {
                val storedToken = fptnTokenStore.save(raw.trim())
                fptnRawToken = storedToken.rawToken
                fptnToken = storedToken.token
                selectedFptnServer = FptnDesktopServerSelection.resolve(
                    userPreferences.fptnServerId,
                    storedToken.token.servers,
                ).server
                fptnImportError = null
                fptnConnectionError = null
                fptnServerPreferenceError = null
            }
            FptnTokenParseResult.UnsupportedScheme ->
                fptnImportErrorMessage.setResource("desktop_engine_fptn_scheme")
            FptnTokenParseResult.InvalidToken ->
                fptnImportErrorMessage.setResource("desktop_engine_fptn_invalid")
        }
    } catch (_: Exception) {
        fptnImportErrorMessage.setResource("desktop_engine_fptn_save")
    }
    return fptnImportError == null
}

internal val DesktopAppState.importFptnToken: () -> Unit get() = { startFptnTokenImport() }

private class FptnFileError(val reason: Reason) : IllegalArgumentException() {
    enum class Reason { TOO_LARGE, NOT_FILE, ENCODING }
}

private fun readFptnTokenFile(file: File): String {
    if (file.length() > MAX_FPTN_TOKEN_BYTES) throw FptnFileError(FptnFileError.Reason.TOO_LARGE)
    if (!file.isFile) throw FptnFileError(FptnFileError.Reason.NOT_FILE)
    return file.inputStream().use { input ->
        val bytes = input.readNBytes((MAX_FPTN_TOKEN_BYTES + 1).toInt())
        if (bytes.size > MAX_FPTN_TOKEN_BYTES) throw FptnFileError(FptnFileError.Reason.TOO_LARGE)
        decodeFptnToken(bytes)
    }
}

private fun decodeFptnToken(bytes: ByteArray): String = try {
    bytes.decodeToString(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    throw FptnFileError(FptnFileError.Reason.ENCODING)
}

internal fun DesktopAppState.startFptnTokenImport(read: (File) -> String = ::readFptnTokenFile) {
    if (fptnTokenImportJob?.isActive == true || !fptnTokenChangeAllowed()) return
    val file = ui.chooseFptnTokenFile(userPreferences.languageTag) ?: return
    if (fptnTokenImportJob?.isActive == true || !fptnTokenChangeAllowed()) return
    val originalToken = fptnToken
    val originalServer = selectedFptnServer
    val originalServerId = userPreferences.fptnServerId
    fptnImportError = null
    fptnTokenImportJob = coroutineScope.launch(Dispatchers.Main) {
        val result = readDesktopProfileFile(file, read)
        if (fptnToken !== originalToken ||
            selectedFptnServer != originalServer ||
            userPreferences.fptnServerId != originalServerId
        ) {
            return@launch
        }
        if (fptnImportError != null || !fptnTokenChangeAllowed()) return@launch
        result.fold(
            onSuccess = { saveFptnTokenText(it) },
            onFailure = {
                val key = when ((it as? FptnFileError)?.reason) {
                    FptnFileError.Reason.TOO_LARGE -> "desktop_engine_fptn_file_size"
                    FptnFileError.Reason.NOT_FILE -> "desktop_engine_fptn_file_type"
                    FptnFileError.Reason.ENCODING -> "desktop_engine_fptn_file_encoding"
                    null -> "desktop_engine_fptn_import"
                }
                fptnImportErrorMessage.setResource(key)
            },
        )
    }
}

internal val DesktopAppState.fptnAutomaticSelection: Boolean
    get() = FptnDesktopServerSelection.pinnedId(userPreferences.fptnServerId, fptnToken?.servers.orEmpty()) == null

internal val DesktopAppState.fptnServerCandidates: List<FptnDesktopServer>
    get() = if (selectedFptnServer == null) {
        emptyList()
    } else {
        FptnDesktopServerSelection.candidates(userPreferences.fptnServerId, fptnToken?.servers.orEmpty())
    }

internal val DesktopAppState.selectFptnServer: (FptnDesktopServer) -> Unit get() = { server ->
    if (fptnToken?.servers?.contains(server) == true) saveFptnServerSelection(server)
}

internal fun DesktopAppState.selectAutomaticFptnServer() {
    if (!fptnToken?.servers.isNullOrEmpty()) saveFptnServerSelection(null)
}

private fun DesktopAppState.saveFptnServerSelection(server: FptnDesktopServer?) {
    if (fptnSettingsChangeBlocked()) {
        fptnServerPreferenceErrorMessage.setResource("desktop_engine_fptn_busy_server")
        return
    }
    val updated = userPreferences.copy(fptnServerId = server?.let(FptnDesktopServerSelection::serverId))
    runCatching { preferencesStore.save(updated) }
        .onSuccess {
            userPreferences = updated
            selectedFptnServer = server ?: fptnToken?.servers?.firstOrNull()
            fptnServerPreferenceError = null
        }
        .onFailure { fptnServerPreferenceErrorMessage.setResource("desktop_engine_fptn_server_save") }
}

internal fun DesktopAppState.updateFptnBypassMethod(method: FptnBypassMethod) {
    if (fptnSettingsChangeBlocked()) return
    val updated = userPreferences.copy(fptnBypassMethod = method)
    runCatching { preferencesStore.save(updated) }
        .onSuccess {
            userPreferences = updated
            fptnServerPreferenceError = null
        }
        .onFailure { fptnServerPreferenceErrorMessage.setResource("desktop_engine_fptn_bypass_save") }
}

internal fun DesktopAppState.updateFptnExperimentalSettings(
    network: Boolean, ip: Boolean, attempts: Int, pause: Int, reset: Boolean,
) {
    if (desktopBackupBusy || preferenceGenerationBlocked) return
    val updated = userPreferences.copy(
        fptnReconnectOnNetworkChange = network, fptnReconnectOnIpChange = ip,
        fptnMaxReconnectAttempts = attempts, fptnReconnectPauseSeconds = pause,
        fptnResetServerOnDisconnect = reset,
    )
    runCatching { preferencesStore.save(updated) }
        .onSuccess {
            userPreferences = updated
            fptnServerPreferenceError = null
        }
        .onFailure { fptnServerPreferenceErrorMessage.setResource("desktop_engine_fptn_settings_save") }
}

internal val DesktopAppState.updateFptnSni: (String) -> Unit get() = save@{ candidate ->
    if (desktopBackupBusy || preferenceGenerationBlocked) return@save
    val result = DesktopFptnSniSettings.save(preferencesStore, userPreferences, candidate)
    result.preferences?.let { updated ->
        userPreferences = updated
        fptnSni = updated.fptnSniDomain
        fptnSniDraft = updated.fptnSniDomain
    }
    when (result.error) {
        FptnSniSaveError.INVALID -> fptnSniErrorMessage.setResource("desktop_engine_fptn_sni_invalid")
        FptnSniSaveError.SAVE -> fptnSniErrorMessage.setResource("desktop_engine_fptn_sni_save")
        null -> fptnSniError = null
    }
}

internal val DesktopAppState.saveFptnSni: () -> Unit get() = { updateFptnSni(fptnSniDraft) }

internal val DesktopAppState.resetFptnSni: () -> Unit get() = { updateFptnSni(DEFAULT_FPTN_SNI_DOMAIN) }

internal val DesktopAppState.updateFptnSniDraft: (String) -> Unit get() = { draft ->
    fptnSniDraft = draft
    fptnSniError = null
}

internal val DesktopAppState.disconnectFptn: () -> Unit get() = {
    fptnConnectionError = null
    cancelDesktopIpMetadataLookup()
    val disconnect = policyRuntime.disconnectIfOwnedBy("fptn")
    if (disconnect != null) {
        refreshFptnAfterDisconnect(disconnect)
    } else if (policyRuntime.snapshot().sharedPolicyOwns("fptn")) {
        fptnConnectionError = SHARED_POLICY_ENGINE_MESSAGE
    } else {
        fptnConnection.disconnect()
        fptnSnapshot = fptnConnection.snapshot()
    }
}

private fun DesktopAppState.refreshFptnAfterDisconnect(disconnect: CompletableFuture<Boolean>) {
    disconnect.whenComplete { stopped, failure ->
        SwingUtilities.invokeLater {
            fptnSnapshot = fptnConnection.snapshot()
            val policy = policyRuntime.snapshot()
            if ((stopped != true || failure != null) && policy.engineId == "fptn") {
                fptnConnectionErrorMessage.setResource("desktop_engine_fptn_disconnect")
            }
        }
    }
}

internal fun DesktopAppState.disconnectPolicyForTakeover(session: PolicySession, prepare: () -> Boolean) {
    val disconnect = policyRuntime.disconnectSessionForTakeover(session, prepare) ?: return
    val isFptn = session.engineId == "fptn"
    if (isFptn) fptnConnectionError = null
    cancelDesktopIpMetadataLookup()
    cancelHomeSwitch()
    if (isFptn) refreshFptnAfterDisconnect(disconnect)
}

internal val DesktopAppState.disconnectByeDpi: () -> Unit get() = {
    cancelDesktopIpMetadataLookup()
    val policy = policyRuntime.snapshot()
    val owner = policy.engineId
    val disconnect = owner?.takeIf(DesktopEngineSessionVerifier::isPolicyByeDpiEngine)
        ?.let(policyRuntime::disconnectIfOwnedBy)
    if (disconnect != null) {
        disconnect.whenComplete { stopped, failure ->
            SwingUtilities.invokeLater {
                val snapshot = policyRuntime.snapshot()
                byeDpiState = if (DesktopEngineSessionVerifier.isPolicyByeDpiEngine(snapshot.engineId)) {
                    snapshot.state
                } else {
                    byeDpiRuntime.state
                }
                if (stopped != true || failure != null) {
                    byeDpiFailure = "Не удалось остановить ByeDPI. Повторите отключение."
                }
            }
        }
    } else if (policy.sharedPolicyOwns("byedpi") || policy.sharedPolicyOwns("byedpi-singbox")) {
        byeDpiFailure = SHARED_POLICY_ENGINE_MESSAGE
    } else if (!byeDpiOperationPending) {
        byeDpiOperationPending = true
        coroutineScope.launch {
            try {
                withContext(Dispatchers.IO) { byeDpiRuntime.stop() }
            } catch (failure: Exception) {
                byeDpiFailure = failure.message ?: "Не удалось остановить ByeDPI."
            } finally {
                byeDpiState = byeDpiRuntime.state
                byeDpiFailure = byeDpiRuntime.failure?.message ?: byeDpiFailure
                byeDpiOperationPending = false
            }
        }
    }
}

internal val DesktopAppState.registerMasqueProfile: () -> Unit get() = {
    if (!masqueBusy && !desktopBackupRestoring) {
        masqueBusy = true
        masqueError = null
        coroutineScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val profile = DesktopProxyEngineFactory.registerMasque(acceptedTerms = true)
                    DesktopMasqueSettings(profile = profile, transport = masqueSettings.transport).also {
                        masqueProfileStore.save(it)
                    }
                }
            }
            result.onSuccess { masqueSettings = it }
                .onFailure { masqueErrorMessage.setResource("desktop_engine_masque_register") }
            masqueBusy = false
        }
    }
}

internal val DesktopAppState.clearMasqueProfile: () -> Unit get() = clear@{
    if (desktopBackupBusy || preferenceGenerationBlocked) return@clear
    if (proxyConnectionSnapshot.state == DesktopVpnController.State.STOPPED &&
        !proxyConnectionSnapshot.operationPending &&
        !masqueBusy
    ) {
        masqueBusy = true
        coroutineScope.launch {
            val cleared = masqueSettings.copy(profile = null)
            val result = withContext(Dispatchers.IO) { runCatching { masqueProfileStore.save(cleared) } }
            result.onSuccess {
                masqueSettings = cleared
                masqueError = null
            }
            result.onFailure { masqueErrorMessage.setResource("desktop_engine_masque_delete") }
            masqueBusy = false
        }
    } else {
        masqueErrorMessage.setResource("desktop_engine_masque_busy")
    }
}

internal val DesktopAppState.saveMasqueTransport: (MasqueTransport) -> Unit get() = { transport ->
    if (!masqueBusy && !desktopBackupBusy && !preferenceGenerationBlocked) {
        runCatching { masqueProfileStore.updateTransport(transport) }
            .onSuccess { updated ->
                masqueSettings = updated
                masqueError = null
            }
            .onFailure { masqueErrorMessage.setResource("desktop_engine_masque_transport") }
    }
}

internal val DesktopAppState.setMasqueAutoEnabled: (Boolean) -> Unit get() = save@{ enabled ->
    if (desktopBackupBusy || preferenceGenerationBlocked) return@save
    val priority = if (enabled) {
        (userPreferences.engineAutoPriority + DesktopEngineOption.MASQUE.name).distinct()
    } else {
        userPreferences.engineAutoPriority
            .filterNot { it == DesktopEngineOption.MASQUE.name }
            .ifEmpty { DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY }
    }
    val updated = userPreferences.copy(engineAutoPriority = priority)
    runCatching { preferencesStore.save(updated) }
        .onSuccess {
            userPreferences = updated
            masqueError = null
        }
        .onFailure { masqueErrorMessage.setResource("desktop_engine_masque_priority") }
}

internal val DesktopAppState.gfVpnNodes get() = gfVpnController.nodes(gfVpnSettings)

internal val DesktopAppState.saveGfVpnSettings: (GfVpnV2Settings) -> Unit get() = save@{ updated ->
    if (desktopBackupRestoring || gfVpnOperationPending) return@save
    gfVpnController.save(updated)
        .onSuccess {
            if (gfVpnSettings.subscriptionUrls != it.subscriptionUrls) gfVpnPublicPacks = emptyList()
            gfVpnSettings = it
            gfVpnLatencies = emptyMap()
            gfVpnError = null
            gfVpnAutoRefreshError = null
            gfVpnStatusMessage.setResource("desktop_engine_gfvpn_saved")
        }
        .onFailure { gfVpnErrorMessage.setResource("desktop_engine_gfvpn_save") }
}

private fun DesktopAppState.gfVpnInputsUnchanged(original: GfVpnV2Settings, ipv6Enabled: Boolean): Boolean =
    !desktopBackupRestoring && gfVpnSettings == original && userPreferences.ipv6Enabled == ipv6Enabled

/** Publish initial-start cache only when the user has not replaced the settings. */
internal fun DesktopAppState.cacheInitialGfVpnRefresh(
    original: GfVpnV2Settings,
    refresh: GfVpnRefreshResult,
    ipv6Enabled: Boolean,
): Boolean {
    return when {
        !gfVpnInputsUnchanged(original, ipv6Enabled) -> false
        gfVpnController.save(refresh.settings).isFailure -> {
            gfVpnErrorMessage.setResource("desktop_engine_gfvpn_save_servers")
            false
        }
        else -> {
            publishInitialGfVpnSettings(refresh.settings)
            gfVpnLatencies = emptyMap()
            gfVpnErrorMessage.setGfVpnErrors(refresh.errors)
            true
        }
    }
}

internal val DesktopAppState.refreshGfVpn: () -> Unit get() = refresh@{
    if (gfVpnPublicPackLoadBlocked()) return@refresh
    val current = gfVpnSettings
    val startGeneration = gfVpnStartGeneration.get()
    gfVpnBusy = true
    gfVpnError = null
    gfVpnStatusMessage.setResource("desktop_engine_gfvpn_refreshing")
    val ipv6Enabled = userPreferences.ipv6Enabled
    CompletableFuture.supplyAsync {
        gfVpnController.refresh(current, persist = false, ipv6Enabled = ipv6Enabled)
    }.whenComplete { result, _ ->
        SwingUtilities.invokeLater {
            gfVpnBusy = false
            val refreshed = result?.getOrNull()
            if (gfVpnOperationPending ||
                gfVpnStartGeneration.get() != startGeneration ||
                !gfVpnInputsUnchanged(current, ipv6Enabled)
            ) {
                gfVpnStatusMessage.clearResource("desktop_engine_gfvpn_refreshing")
            } else if (refreshed != null && gfVpnController.save(refreshed.first).isSuccess) {
                gfVpnSettings = refreshed.first
                gfVpnLatencies = emptyMap()
                if (refreshed.second.isEmpty()) {
                    gfVpnStatusMessage.setResource(
                        "desktop_engine_gfvpn_updated", gfVpnController.nodes(refreshed.first).size,
                    )
                } else {
                    gfVpnMessage = null
                }
                gfVpnAutoRefreshError = null
                gfVpnErrorMessage.setGfVpnErrors(refreshed.second)
            } else {
                gfVpnMessage = null
                gfVpnErrorMessage.setResource("desktop_engine_gfvpn_refresh")
            }
        }
    }
}

/** The user confirms consent in the screen before this first network request is started. */
internal val DesktopAppState.loadGfVpnCyberportalPacks: () -> Unit get() = load@{
    if (gfVpnPublicPackLoadBlocked()) return@load
    val original = gfVpnSettings
    val startGeneration = gfVpnStartGeneration.get()
    val ipv6Enabled = userPreferences.ipv6Enabled
    gfVpnBusy = true
    gfVpnPublicPacksLoading = true
    gfVpnStatusMessage.setResource("desktop_engine_gfvpn_loading")
    gfVpnError = null
    gfVpnPublicPacks = emptyList()
    coroutineScope.launch {
        try {
            val packs = runInterruptible(Dispatchers.IO) {
                gfVpnController.cyberportalPacks(ipv6Enabled).getOrThrow()
            }
            withContext(Dispatchers.Main) {
                if (!gfVpnOperationPending &&
                    gfVpnStartGeneration.get() == startGeneration &&
                    gfVpnInputsUnchanged(original, ipv6Enabled)
                ) {
                    gfVpnPublicPacks = packs
                    gfVpnStatusMessage.setResource("desktop_engine_gfvpn_packs", packs.size)
                } else {
                    gfVpnStatusMessage.clearResource("desktop_engine_gfvpn_loading")
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            withContext(Dispatchers.Main) {
                if (!gfVpnOperationPending &&
                    gfVpnStartGeneration.get() == startGeneration &&
                    gfVpnInputsUnchanged(original, ipv6Enabled)
                ) {
                    gfVpnMessage = null
                    gfVpnErrorMessage.setResource("desktop_engine_gfvpn_catalog")
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                gfVpnBusy = false
                gfVpnPublicPacksLoading = false
                gfVpnStatusMessage.clearResource("desktop_engine_gfvpn_loading")
            }
        }
    }
}

private fun DesktopAppState.gfVpnPublicPackLoadBlocked(): Boolean =
    listOf(desktopBackupRestoring, gfVpnBusy, gfVpnAutoRefreshPending, gfVpnOperationPending).any { it }

private const val GFVPN_REFRESH_INTERVAL_MS = 6L * 60 * 60 * 1_000
private const val GFVPN_REFRESH_RETRY_MS = 15L * 60 * 1_000

private fun gfVpnRefreshInterval(settings: GfVpnV2Settings): Long =
    if (settings.lastRefreshIncomplete) GFVPN_REFRESH_RETRY_MS else GFVPN_REFRESH_INTERVAL_MS

/** Reuse the desktop subscription cadence; never make the first request on the user's behalf. */
internal fun gfVpnAutomaticRefreshDue(settings: GfVpnV2Settings, now: Long, lastAttempt: Long): Boolean =
    settings.lastRefreshMs > 0L &&
        configuredGfVpnSources(settings).isNotEmpty() &&
        (now < settings.lastRefreshMs || now - settings.lastRefreshMs >= gfVpnRefreshInterval(settings)) &&
        (lastAttempt <= 0L || now < lastAttempt || now - lastAttempt >= GFVPN_REFRESH_RETRY_MS)

/** Background updates do not occupy the user interaction/connection state. The app owns their cancellation. */
internal fun DesktopAppState.refreshDueGfVpn(now: Long = System.currentTimeMillis()) {
    val current = gfVpnSettings
    val blocked = onboarding || desktopBackupRestoring || gfVpnBusy || gfVpnAutoRefreshPending
    if (blocked || gfVpnOperationPending) return
    if (!gfVpnController.supported || !gfVpnAutomaticRefreshDue(current, now, gfVpnLastAutoRefreshAttemptMs)) return
    val ipv6Enabled = userPreferences.ipv6Enabled
    val startGeneration = gfVpnStartGeneration.get()
    gfVpnLastAutoRefreshAttemptMs = now
    gfVpnAutoRefreshPending = true
    coroutineScope.launch {
        try {
            val refresh = runInterruptible(Dispatchers.IO) {
                gfVpnController.refresh(current, persist = false, ipv6Enabled = ipv6Enabled)
            }.getOrNull()
            if (!gfVpnOperationPending &&
                gfVpnStartGeneration.get() == startGeneration &&
                gfVpnInputsUnchanged(current, ipv6Enabled)
            ) {
                if (refresh != null && gfVpnController.save(refresh.first).isSuccess) {
                    gfVpnSettings = refresh.first
                    gfVpnLatencies = emptyMap()
                    gfVpnAutoRefreshErrorMessage.setGfVpnErrors(refresh.second)
                } else {
                    gfVpnAutoRefreshErrorMessage.setResource("desktop_engine_gfvpn_auto")
                }
            }
        } finally {
            gfVpnAutoRefreshPending = false
        }
    }
}

internal val DesktopAppState.measureGfVpn: () -> Unit get() = measure@{
    if (desktopBackupRestoring || gfVpnBusy || gfVpnOperationPending) return@measure
    val current = gfVpnSettings
    val startGeneration = gfVpnStartGeneration.get()
    gfVpnBusy = true
    gfVpnStatusMessage.setResource("desktop_engine_gfvpn_measuring")
    val ipv6Enabled = userPreferences.ipv6Enabled
    CompletableFuture.supplyAsync { gfVpnController.measure(current, ipv6Enabled) }.whenComplete { result, _ ->
        SwingUtilities.invokeLater {
            gfVpnBusy = false
            if (!gfVpnOperationPending &&
                gfVpnStartGeneration.get() == startGeneration &&
                gfVpnInputsUnchanged(current, ipv6Enabled)
            ) {
                gfVpnLatencies = result.orEmpty()
            }
            gfVpnStatusMessage.clearResource("desktop_engine_gfvpn_measuring")
        }
    }
}

internal val DesktopAppState.selectGfVpnNode: (String) -> Unit get() = { selection ->
    saveGfVpnSettings(gfVpnSettings.copy(selection = selection))
}

internal val DesktopAppState.setGfVpnAutoEnabled: (Boolean) -> Unit get() = save@{ enabled ->
    if (desktopBackupBusy || preferenceGenerationBlocked) return@save
    val priority = if (enabled) {
        (userPreferences.engineAutoPriority + DesktopEngineOption.GFVPN.name).distinct()
    } else {
        userPreferences.engineAutoPriority
            .filterNot { it == DesktopEngineOption.GFVPN.name }
            .ifEmpty { DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY }
    }
    val updated = userPreferences.copy(engineAutoPriority = priority)
    runCatching { preferencesStore.save(updated) }
        .onSuccess {
            userPreferences = updated
            gfVpnError = null
        }
        .onFailure { gfVpnErrorMessage.setResource("desktop_engine_gfvpn_priority") }
}

internal val DesktopAppState.gfVpnSessionActive get() = proxyConnectionSnapshot.engineId == GFVPN_ENGINE_ID

internal const val SHARED_POLICY_ENGINE_MESSAGE =
    "Движок используется текущим VPN-подключением. Управляйте им с главного экрана."

/** A secondary egress belongs to the primary policy session, even during failed cleanup. */
internal fun DesktopProxyConnection.Snapshot.sharedPolicyOwns(id: String): Boolean {
    val owner = engineId ?: return false
    if (owner == id) return false
    return id in reservedEngineIds || id in liveEngineIds
}

internal val DesktopAppState.gfVpnSharedPolicyOwned: Boolean
    get() = proxyConnectionSnapshot.sharedPolicyOwns(GFVPN_ENGINE_ID)

internal val DesktopAppState.gfVpnConnectionState get() = if (gfVpnStartCancelling) {
    DesktopVpnController.State.STOPPING
} else if (gfVpnSessionActive || gfVpnSharedPolicyOwned) {
    when {
        proxyConnectionSnapshot.disconnecting -> DesktopVpnController.State.STOPPING
        (proxyConnectionSnapshot.operationPending || gfVpnStartOwner != null) &&
            proxyConnectionSnapshot.state in setOf(
                DesktopVpnController.State.STOPPED, DesktopVpnController.State.FAILED,
            ) ->
            DesktopVpnController.State.STARTING
        else -> proxyConnectionSnapshot.state
    }
} else if (gfVpnStartOwner != null) {
    DesktopVpnController.State.STARTING
} else {
    DesktopVpnController.State.STOPPED
}

internal val DesktopAppState.gfVpnOperationPending get() = gfVpnStartOwner != null ||
    (gfVpnSessionActive || gfVpnSharedPolicyOwned) &&
    proxyConnectionSnapshot.operationPending

internal val DesktopAppState.awaitingWarp get() = userPreferences.awaitingWarpSupport(warpRuntimeSupport)

internal val DesktopAppState.desktopEngineReadiness get() = DesktopEngineReadiness(
    warpSupported = warpRuntimeSupport.canConnect,
    byeDpiSupported = byeDpiCapabilities.availableForFullTunnel,
    byeDpiUnavailableReason = when {
        byeDpiCapabilities.reason == DesktopUiText.byeDpiLinuxPrerequisite -> DesktopUiText.byeDpiLinuxPrerequisite
        byeDpiCapabilities.runtimePlatformSupported ->
            "Полный туннель ByeDPI недоступен на этой платформе. Используйте Linux x86_64 с установленным пакетом Ozero."
        else -> "ByeDPI поддерживается на Linux и Windows x86_64. Для полного туннеля используйте Linux x86_64."
    },
    singboxConfigured = singboxConfiguredForStart,
    masqueConfigured = masqueSettings.profile != null,
    fptnConfigured = fptnToken != null && selectedFptnServer != null,
    urNetworkSupported = UrnetworkDesktopHostAdapter.isSupportedPlatform(),
    gfVpnSupported = gfVpnController.supported,
    gfVpnConfigured = gfVpnController.hasStartInput(gfVpnSettings, gfVpnNodes),
)

internal val DesktopAppState.desktopEngineAvailable: (String) -> Boolean get() = desktopEngineReadiness::isAvailable

internal val DesktopAppState.desktopEngineSupported: (String) -> Boolean get() = desktopEngineReadiness::isSupported

internal val DesktopAppState.manualEngineSetupMessage: (String) -> String? get() = desktopEngineReadiness::setupMessage

internal val DesktopAppState.engineUnavailableReason get() = if (awaitingWarp) {
    null
} else {
    desktopEngineReadiness.unavailableReason(
        userPreferences.manualEngineId?.let(::listOf) ?: userPreferences.engineAutoPriority,
        warpRuntimeSupport.connectionUnavailableReason,
    )
}

internal fun DesktopAppState.requiredPolicyEngineIds(activeEngineId: String): Set<String> {
    return RoutingConfigInspector.requiredEngineIds(routingEditor.config, activeEngineId)
}

internal fun DesktopAppState.configuredProxyEngineIds(
    warpSlot: ru.ozero.desktop.settings.DesktopWarpProfileSlot? = selectedWarpProfile,
): List<String> =
    DesktopPolicyEnginePlan.configuredProxyTargetIds(
        DesktopProxyTargetAvailability(
            singbox = singboxConfiguredForStart,
            byeDpiSingbox = singboxConfiguredForStart && byeDpiCapabilities.availableForFullTunnel,
            byeDpi = byeDpiCapabilities.availableForFullTunnel &&
                System.getProperty("os.name").startsWith("Linux", ignoreCase = true),
            opera = true,
            masque = masqueSettings.profile != null,
            gfVpn = gfVpnController.supported && gfVpnController.hasStartInput(gfVpnSettings, gfVpnNodes),
        ),
    ) + linuxConfiguredNativeTargetIds(warpSlot)
