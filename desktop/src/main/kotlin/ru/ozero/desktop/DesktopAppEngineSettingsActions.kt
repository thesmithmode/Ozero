package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.engines.fptn.FptnDesktopTokenParser
import ru.ozero.desktop.engines.fptn.FptnTokenParseResult
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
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
import ru.ozero.desktop.settings.DesktopMasterDnsConfig
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutingConfigInspector

internal fun DesktopAppState.saveFptnTokenText(raw: String): Boolean {
    if (raw.length > MAX_FPTN_TOKEN_BYTES || raw.toByteArray().size > MAX_FPTN_TOKEN_BYTES) {
        fptnImportError = "Токен слишком большой."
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
            FptnTokenParseResult.UnsupportedScheme -> fptnImportError = "Поддерживаются токены fptn: и fptnb:."
            FptnTokenParseResult.InvalidToken -> fptnImportError = "Не удалось прочитать токен FPTN."
        }
    } catch (_: Exception) {
        fptnImportError = "Не удалось сохранить токен FPTN."
    }
    return fptnImportError == null
}

internal val DesktopAppState.importFptnToken: () -> Unit get() = {
    val file = ui.chooseFptnTokenFile()
    if (file != null) {
        try {
            require(file.length() <= MAX_FPTN_TOKEN_BYTES) { "Файл токена слишком большой." }
            val raw = file.inputStream().use { input ->
                val bytes = input.readNBytes((MAX_FPTN_TOKEN_BYTES + 1).toInt())
                require(bytes.size <= MAX_FPTN_TOKEN_BYTES) { "Файл токена слишком большой." }
                String(bytes, Charsets.UTF_8)
            }
            saveFptnTokenText(raw)
        } catch (failure: Exception) {
            fptnImportError = failure.message ?: "Не удалось импортировать токен FPTN."
        }
    }
}

internal val DesktopAppState.selectFptnServer: (FptnDesktopServer) -> Unit get() = { server ->
    if (fptnToken?.servers?.contains(server) == true) {
        val updated = userPreferences.copy(fptnServerId = FptnDesktopServerSelection.serverId(server))
        runCatching { preferencesStore.save(updated) }
            .onSuccess {
                userPreferences = updated
                selectedFptnServer = server
                fptnServerPreferenceError = null
            }
            .onFailure { fptnServerPreferenceError = "Не удалось сохранить сервер FPTN." }
    }
}

internal val DesktopAppState.updateFptnSni: (String) -> Unit get() = { candidate ->
    val result = DesktopFptnSniSettings.save(preferencesStore, userPreferences, candidate)
    result.preferences?.let { updated ->
        userPreferences = updated
        fptnSni = updated.fptnSniDomain
        fptnSniDraft = updated.fptnSniDomain
    }
    fptnSniError = result.error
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
    } else {
        fptnConnection.disconnect()
        fptnSnapshot = fptnConnection.snapshot()
    }
}

private fun DesktopAppState.refreshFptnAfterDisconnect(disconnect: CompletableFuture<Boolean>) {
    disconnect.whenComplete { _, _ ->
        SwingUtilities.invokeLater { fptnSnapshot = fptnConnection.snapshot() }
    }
}

internal fun DesktopAppState.disconnectPolicyForTakeover(session: PolicySession) {
    if (policyRuntime.currentPolicySession !== session) return
    val isFptn = session.engineId == "fptn"
    if (isFptn) fptnConnectionError = null
    cancelDesktopIpMetadataLookup()
    val disconnect = policyRuntime.disconnectSession(session)
    if (isFptn) refreshFptnAfterDisconnect(disconnect)
}

internal val DesktopAppState.disconnectByeDpi: () -> Unit get() = {
    cancelDesktopIpMetadataLookup()
    val disconnect = policyRuntime.disconnectIfOwnedBy("byedpi-singbox")
    if (disconnect != null) {
        disconnect.whenComplete { stopped, failure ->
            SwingUtilities.invokeLater {
                val snapshot = policyRuntime.snapshot()
                byeDpiState = if (snapshot.engineId == "byedpi-singbox") snapshot.state else byeDpiRuntime.state
                if (stopped != true || failure != null) {
                    byeDpiFailure = "Не удалось остановить ByeDPI. Повторите отключение."
                }
            }
        }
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
    if (!masqueBusy) {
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
                .onFailure { masqueError = "Не удалось зарегистрировать MASQUE-профиль. Проверьте сеть и журнал." }
            masqueBusy = false
        }
    }
}

internal val DesktopAppState.clearMasqueProfile: () -> Unit get() = {
    if (proxyConnectionSnapshot.state == DesktopVpnController.State.STOPPED &&
        !proxyConnectionSnapshot.operationPending &&
        !masqueBusy
    ) {
        masqueBusy = true
        coroutineScope.launch {
            val cleared = masqueSettings.copy(profile = null)
            val result = withContext(Dispatchers.IO) { runCatching { masqueProfileStore.save(cleared) } }
            result.onSuccess { masqueSettings = cleared }
                .onFailure { masqueError = "Не удалось удалить MASQUE-профиль." }
            masqueBusy = false
        }
    } else {
        masqueError = "Отключите VPN перед изменением MASQUE-профиля."
    }
}

internal val DesktopAppState.saveMasqueTransport: (MasqueTransport) -> Unit get() = { transport ->
    if (!masqueBusy) {
        val updated = masqueSettings.copy(transport = transport)
        runCatching { masqueProfileStore.save(updated) }
            .onSuccess {
                masqueSettings = updated
                masqueError = null
            }
            .onFailure { masqueError = "Не удалось сохранить транспорт MASQUE." }
    }
}

internal val DesktopAppState.setMasqueAutoEnabled: (Boolean) -> Unit get() = { enabled ->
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
        .onFailure { masqueError = "Не удалось сохранить Auto-приоритет MASQUE." }
}

internal val DesktopAppState.saveMasterDnsConfig: (String, List<String>) -> Unit get() = { toml, resolvers ->
    runCatching {
        DesktopMasterDnsConfig(toml, resolvers).also(masterDnsConfigStore::save)
    }
        .onSuccess {
            masterDnsConfig = it
            masterDnsError = null
        }
        .onFailure { masterDnsError = "Не удалось сохранить конфигурацию MasterDNS." }
}

internal val DesktopAppState.setMasterDnsAutoEnabled: (Boolean) -> Unit get() = { enabled ->
    val priority = if (enabled) {
        (userPreferences.engineAutoPriority + DesktopEngineOption.MASTERDNS.name).distinct()
    } else {
        userPreferences.engineAutoPriority
            .filterNot { it == DesktopEngineOption.MASTERDNS.name }
            .ifEmpty { DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY }
    }
    val updated = userPreferences.copy(engineAutoPriority = priority)
    runCatching { preferencesStore.save(updated) }
        .onSuccess {
            userPreferences = updated
            masterDnsError = null
        }
        .onFailure { masterDnsError = "Не удалось сохранить Auto-приоритет MasterDNS." }
}

internal val DesktopAppState.masterDnsSessionActive get() = proxyConnectionSnapshot.engineId ==
    DesktopProxyEngineFactory.MASTER_DNS_ID

internal val DesktopAppState.masterDnsConnectionState get() = if (masterDnsSessionActive) {
    when {
        proxyConnectionSnapshot.disconnecting -> DesktopVpnController.State.STOPPING
        proxyConnectionSnapshot.operationPending &&
            proxyConnectionSnapshot.state == DesktopVpnController.State.STOPPED ->
            DesktopVpnController.State.STARTING
        else -> proxyConnectionSnapshot.state
    }
} else {
    DesktopVpnController.State.STOPPED
}

internal val DesktopAppState.masterDnsOperationPending get() = masterDnsSessionActive &&
    proxyConnectionSnapshot.operationPending

internal val DesktopAppState.disconnectMasterDns: () -> Unit get() = {
    val disconnect = policyRuntime.disconnectIfOwnedBy(DesktopProxyEngineFactory.MASTER_DNS_ID)
    if (disconnect != null) {
        masterDnsError = null
        cancelDesktopIpMetadataLookup()
        disconnect.whenComplete { stopped, failure ->
            if (stopped != true || failure != null) {
                SwingUtilities.invokeLater {
                    masterDnsError = "Не удалось остановить MasterDNS. Повторите отключение."
                }
            }
        }
    }
}

internal val DesktopAppState.gfVpnNodes get() = gfVpnController.nodes(gfVpnSettings)

internal val DesktopAppState.saveGfVpnSettings: (GfVpnV2Settings) -> Unit get() = { updated ->
    gfVpnController.save(updated)
        .onSuccess {
            gfVpnSettings = it
            gfVpnLatencies = emptyMap()
            gfVpnError = null
            gfVpnMessage = "Настройки gfVPN сохранены."
        }
        .onFailure { gfVpnError = "Не удалось сохранить настройки gfVPN." }
}

internal val DesktopAppState.refreshGfVpn: () -> Unit get() = {
    val current = gfVpnSettings
    gfVpnBusy = true
    gfVpnError = null
    gfVpnMessage = "Обновление подписок…"
    CompletableFuture.supplyAsync { gfVpnController.refresh(current, persist = false) }.whenComplete { result, _ ->
        SwingUtilities.invokeLater {
            gfVpnBusy = false
            val refreshed = result?.getOrNull()
            if (gfVpnSettings != current) {
                gfVpnMessage = null
            } else if (refreshed != null && gfVpnController.save(refreshed.first).isSuccess) {
                gfVpnSettings = refreshed.first
                gfVpnLatencies = emptyMap()
                gfVpnMessage = "Подписки обновлены: серверов — " + gfVpnController.nodes(refreshed.first).size + "."
                gfVpnError = refreshed.second.takeIf { it.isNotEmpty() }?.joinToString(separator = "; ")
            } else {
                gfVpnMessage = null
                gfVpnError = "Не удалось обновить подписки gfVPN."
            }
        }
    }
}

internal val DesktopAppState.measureGfVpn: () -> Unit get() = {
    val current = gfVpnSettings
    gfVpnBusy = true
    gfVpnMessage = "Проверка задержки…"
    val ipv6Enabled = userPreferences.ipv6Enabled
    CompletableFuture.supplyAsync { gfVpnController.measure(current, ipv6Enabled) }.whenComplete { result, _ ->
        SwingUtilities.invokeLater {
            gfVpnBusy = false
            gfVpnLatencies = result.orEmpty()
            gfVpnMessage = null
        }
    }
}

internal val DesktopAppState.selectGfVpnNode: (String) -> Unit get() = { selection ->
    saveGfVpnSettings(gfVpnSettings.copy(selection = selection))
}

internal val DesktopAppState.setGfVpnAutoEnabled: (Boolean) -> Unit get() = { enabled ->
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
        .onFailure { gfVpnError = "Не удалось сохранить Auto-приоритет gfVPN." }
}

internal val DesktopAppState.gfVpnSessionActive get() = proxyConnectionSnapshot.engineId == GFVPN_ENGINE_ID

internal val DesktopAppState.gfVpnConnectionState get() = if (gfVpnSessionActive) {
    when {
        proxyConnectionSnapshot.disconnecting -> DesktopVpnController.State.STOPPING
        proxyConnectionSnapshot.operationPending &&
            proxyConnectionSnapshot.state == DesktopVpnController.State.STOPPED ->
            DesktopVpnController.State.STARTING
        else -> proxyConnectionSnapshot.state
    }
} else {
    DesktopVpnController.State.STOPPED
}

internal val DesktopAppState.gfVpnOperationPending get() = gfVpnSessionActive &&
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
    singboxConfigured = profile != null,
    operaConfigured = userPreferences.operaServerAddress != null,
    masqueConfigured = masqueSettings.profile != null,
    masterDnsConfigured = masterDnsConfig.configToml.isNotBlank() && masterDnsConfig.resolvers.isNotEmpty(),
    fptnConfigured = fptnToken != null && selectedFptnServer != null,
    urNetworkSupported = UrnetworkDesktopHostAdapter.isSupportedPlatform(),
    gfVpnSupported = gfVpnController.supported,
    gfVpnConfigured = gfVpnNodes.isNotEmpty(),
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

internal fun DesktopAppState.configuredProxyEngineIds(): List<String> =
    DesktopPolicyEnginePlan.configuredProxyTargetIds(
        DesktopProxyTargetAvailability(
            singbox = profile != null,
            byeDpiSingbox = profile != null && byeDpiCapabilities.availableForFullTunnel,
            opera = userPreferences.operaServerAddress != null,
            masque = masqueSettings.profile != null,
            masterDns = masterDnsConfig.configToml.isNotBlank() && masterDnsConfig.resolvers.isNotEmpty(),
        ),
    )
