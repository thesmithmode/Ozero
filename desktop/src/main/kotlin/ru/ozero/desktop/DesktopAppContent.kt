package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DesktopAboutScreen
import ru.ozero.desktop.settings.DesktopAutoModeSettingsScreen
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopGfVpnActions
import ru.ozero.desktop.settings.DesktopGfVpnSettingsScreen
import ru.ozero.desktop.settings.DesktopLanguageScreen
import ru.ozero.desktop.settings.DesktopLogExport
import ru.ozero.desktop.settings.DesktopMasqueSettingsScreen
import ru.ozero.desktop.settings.DesktopMasterDnsSettingsScreen
import ru.ozero.desktop.settings.DesktopOperaSettingsScreen
import ru.ozero.desktop.settings.DesktopRoutingScreen
import ru.ozero.desktop.settings.DesktopRoutingValueChecker
import ru.ozero.desktop.settings.DesktopRunningProcesses
import ru.ozero.desktop.settings.DesktopServersScreen
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopTrafficStatsScreen
import ru.ozero.desktop.settings.DesktopWarpTransport
import ru.ozero.desktop.settings.DesktopWarpTransportToggle
import ru.ozero.desktop.settings.FptnDesktopSettingsScreen
import ru.ozero.desktop.settings.FptnSniEditorUiActions
import ru.ozero.desktop.settings.FptnSniEditorUiState
import ru.ozero.desktop.settings.SingboxProfileSettingsScreen
import ru.ozero.desktop.settings.SingboxSubscriptionActions
import ru.ozero.desktop.settings.SingboxSubscriptionSelection
import ru.ozero.desktop.settings.SingboxSubscriptionState
import ru.ozero.desktop.settings.UrnetworkDesktopSettingsScreen
import ru.ozero.desktop.settings.WarpProfileActions
import ru.ozero.desktop.settings.WarpProfileSettingsScreen
import ru.ozero.desktop.settings.desktopWarpTransportManualEngine
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.desktopRouteConflictInstructions
import ru.ozero.desktop.vpn.core.desktopRouteConflictTitle

@Composable
internal fun DesktopAppState.DesktopAppContent() {
    OzeroDesktopTheme(languageTag = DesktopStrings.resolveTag(userPreferences.languageTag)) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = OzeroDesktopPalette.Bg0,
        ) {
            if (onboarding) {
                DesktopOnboardingScreen(
                    initialMode = appMode,
                    importBusy = desktopBackupBusy,
                    importMessage = desktopBackupMessage,
                    onImport = importDesktopBackup,
                    onComplete = { mode ->
                        val updated = userPreferences.copy(appMode = mode)
                        runCatching { preferencesStore.save(updated) }
                            .onSuccess {
                                userPreferences = updated
                                appMode = mode
                                onboarding = false
                            }.isSuccess
                    },
                    languageTag = userPreferences.languageTag,
                    onLanguageSelect = { tag ->
                        val updated = userPreferences.copy(languageTag = tag)
                        runCatching { preferencesStore.save(updated, onboardingPending = true) }
                            .onSuccess { userPreferences = updated }
                    },
                )
                return@Surface
            }
            val policyResult = policyRuntime.currentPolicySession?.probeResult
            val access = desktopHomeAccess(proxyConnectionSnapshot, byeDpiState, policyProbe != null, policyResult)
            DesktopSessionContent(access, checkPolicy = policyProbe != null) {
                if (selectedTab == DesktopTab.Home) {
                    OzeroDesktopBackground(
                        state = desktopHomeBackdropState(
                            connectionSnapshot,
                            warpConnectionSnapshot,
                            proxyConnectionSnapshot,
                            byeDpiState,
                            access,
                        ),
                        content = {},
                    )
                }
                Column(modifier = Modifier.fillMaxSize()) {
                    if (selectedTab != DesktopTab.Home) {
                        DesktopHeader(
                            title = desktopScreenTitle(selectedTab, settingsDestination),
                            onBack = navigationState::back,
                        )
                    }
                    when (selectedTab) {
                        DesktopTab.Home -> HomePage(
                            modifier = Modifier.weight(1f),
                            model = DesktopHomePageModel(
                                profileError = profileError,
                                session = DesktopHomePageSession(
                                    connection = DesktopHomePageConnection(
                                        snapshot = connectionSnapshot,
                                        activeProxyEndpoint = proxyConnectionSnapshot.activeProxyEndpoint,
                                        ipMetadata = desktopHomeIpMetadata(
                                            access,
                                            activeEngineId,
                                            policyResult,
                                            desktopConnectionIpMetadata,
                                        ),
                                    ),
                                    warpSnapshot = warpConnectionSnapshot,
                                    otherSession = DesktopHomeOtherSession(
                                        active = autoConnectPending ||
                                            urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED ||
                                            fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                            fptnSnapshot.operationPending ||
                                            byeDpiState != DesktopVpnController.State.STOPPED ||
                                            byeDpiOperationPending ||
                                            warpSessionBusy ||
                                            proxyConnectionSnapshot.operationPending ||
                                            proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED,
                                        label = if (autoConnectPending) {
                                            desktopEngineLogLabel(userPreferences.manualEngineId)
                                        } else if (urNetworkSnapshot.state !=
                                            UrnetworkDesktopConnection.State.STOPPED
                                        ) {
                                            "URnetwork"
                                        } else if (fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                            fptnSnapshot.operationPending
                                        ) {
                                            "FPTN"
                                        } else if (byeDpiState != DesktopVpnController.State.STOPPED ||
                                            byeDpiOperationPending
                                        ) {
                                            "ByeDPI"
                                        } else if (warpSessionBusy) {
                                            "WARP"
                                        } else if (proxyConnectionSnapshot.operationPending ||
                                            proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED
                                        ) {
                                            proxyConnectionSnapshot.engineId ?: "Proxy"
                                        } else {
                                            null
                                        },
                                        state = if (autoConnectPending) {
                                            DesktopVpnController.State.STARTING
                                        } else if (urNetworkSnapshot.state !=
                                            UrnetworkDesktopConnection.State.STOPPED
                                        ) {
                                            urNetworkSnapshot.state.toVpnControllerState()
                                        } else if (fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                            fptnSnapshot.operationPending
                                        ) {
                                            fptnSnapshot.state
                                        } else if (byeDpiState != DesktopVpnController.State.STOPPED ||
                                            byeDpiOperationPending
                                        ) {
                                            byeDpiState
                                        } else if (proxyConnectionSnapshot.operationPending ||
                                            proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED
                                        ) {
                                            proxyConnectionSnapshot.state
                                        } else if (warpSessionBusy) {
                                            warpConnectionSnapshot.state.toVpnControllerState()
                                        } else {
                                            DesktopVpnController.State.STOPPED
                                        },
                                        operationPending = fptnSnapshot.operationPending ||
                                            byeDpiOperationPending ||
                                            warpConnectionSnapshot.operationPending ||
                                            proxyConnectionSnapshot.operationPending ||
                                            autoConnectPending ||
                                            urNetworkSnapshot.state in setOf(
                                                UrnetworkDesktopConnection.State.STARTING,
                                                UrnetworkDesktopConnection.State.STOPPING,
                                            ),
                                    ),
                                    liveTraffic = liveTraffic,
                                    access = access,
                                ),
                                controls = DesktopHomePageControls(
                                    appMode = appMode,
                                    manualEngineId = userPreferences.manualEngineId,
                                    engineAutoPriority = userPreferences.engineAutoPriority,
                                    supportedEngineIds = supportedEngineIds,
                                    selectedEngineAvailable = !awaitingWarp &&
                                        (
                                            userPreferences.manualEngineId?.let(desktopEngineAvailable)
                                                ?: userPreferences.engineAutoPriority.any(desktopEngineAvailable)
                                            ),
                                    selectedEngineSupported = userPreferences.manualEngineId
                                        ?.let(desktopEngineSupported) == true,
                                    engineIdsNeedingConfiguration = engineIdsNeedingConfiguration,
                                    unavailableReason = engineUnavailableReason,
                                    showSwitchEngine = activeEngineId != null &&
                                        !autoConnectPending &&
                                        userPreferences.manualEngineId?.let {
                                            it != activeEngineId && desktopEngineAvailable(it)
                                        } == true,
                                ),
                                autoConnectAtLaunch =
                                autoConnectAtLaunch && !autoConnectStartupHandled && !awaitingWarp,
                                showCancelConnect = autoConnectPending ||
                                    access == DesktopHomeAccess.Checking ||
                                    warpRegistrationInProgress ||
                                    (
                                        proxyConnectionSnapshot.operationPending &&
                                            !proxyConnectionSnapshot.disconnecting
                                        ) ||
                                    (connectionSnapshot.operationPending && !connectionSnapshot.disconnecting) ||
                                    (
                                        warpConnectionSnapshot.operationPending &&
                                            warpConnectionSnapshot.state == DesktopWarpConnection.State.STARTING
                                        ) ||
                                    (
                                        fptnSnapshot.operationPending &&
                                            fptnSnapshot.state == DesktopVpnController.State.STARTING
                                        ) ||
                                    (byeDpiOperationPending && byeDpiState == DesktopVpnController.State.STARTING) ||
                                    urNetworkSnapshot.state == UrnetworkDesktopConnection.State.STARTING,
                            ),
                            actions = DesktopHomePageActions(
                                onAutoConnectHandled = { autoConnectStartupHandled = true },
                                onAutoConnectUnavailable = {
                                    autoStartError =
                                        "Автоподключение не выполнено: настройте выбранный движок и его профиль."
                                },
                                onManualEngineSelect = { engineId ->
                                    val updatedPreferences = userPreferences.copy(manualEngineId = engineId)
                                    runCatching { preferencesStore.save(updatedPreferences) }
                                        .onSuccess {
                                            warpConnection.clearRecoverableFailure()
                                            profileError = null
                                            warpProfileError = null
                                            userPreferences = updatedPreferences
                                        }
                                        .onFailure {
                                            profileSaveError =
                                                "Не удалось сохранить выбранный движок в настройках ПК."
                                        }.isSuccess
                                },
                                onCancelConnect = {
                                    cancelDesktopIpMetadataLookup()
                                    val cancelled = when {
                                        autoConnectPending -> autoConnectCoordinator.cancel()
                                        access == DesktopHomeAccess.Checking -> policyRuntime.cancelConnect()
                                        engineSwitch.cancelDuringCleanup() -> true
                                        proxyConnectionSnapshot.operationPending &&
                                            !proxyConnectionSnapshot.disconnecting ->
                                            when (proxyConnectionSnapshot.engineId) {
                                                "warp" -> cancelWarpConnect()
                                                "fptn" -> fptnConnection.cancelConnect() ||
                                                    policyRuntime.cancelConnect()
                                                "byedpi-singbox" -> policyRuntime.cancelConnect()
                                                "urnetwork" ->
                                                    policyRuntime.cancelConnect() || urNetworkConnection.cancelConnect()
                                                else -> policyRuntime.cancelConnect() || connection.cancelConnect()
                                            }
                                        warpRegistrationInProgress -> cancelWarpConnect()
                                        warpConnectionSnapshot.operationPending -> warpConnection.cancelConnect()
                                        fptnSnapshot.operationPending -> fptnConnection.cancelConnect()
                                        byeDpiOperationPending ->
                                            policyRuntime.cancelConnect() || byeDpiRuntime.cancelConnect()
                                        urNetworkSnapshot.state == UrnetworkDesktopConnection.State.STARTING ->
                                            policyRuntime.cancelConnect() || urNetworkConnection.cancelConnect()
                                        connectionSnapshot.operationPending -> connection.cancelConnect()
                                        else -> false
                                    }
                                    if (!cancelled) {
                                        profileError =
                                            "Подключение уже завершилось; проверьте состояние соединения."
                                    }
                                },
                                onConnect = connectDesktopEngine,
                                onDisconnect = {
                                    cancelDesktopIpMetadataLookup()
                                    policyRuntime.disconnect()
                                },
                                onDisconnectOther = {
                                    cancelDesktopIpMetadataLookup()
                                    if (proxyConnectionSnapshot.engineId in setOf("urnetwork", "warp")) {
                                        policyRuntime.disconnect()
                                    } else if (proxyConnectionSnapshot.engineId == "fptn") {
                                        disconnectFptn()
                                    } else if (urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED) {
                                        coroutineScope.launch {
                                            runCatching {
                                                withContext(Dispatchers.IO) { urNetworkConnection.disconnect() }
                                            }.onFailure {
                                                profileError = it.message ?: "Не удалось отключить URnetwork."
                                            }
                                            urNetworkSnapshot = urNetworkConnection.snapshot()
                                        }
                                    } else if (fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                        fptnSnapshot.operationPending
                                    ) {
                                        disconnectFptn()
                                    } else if (byeDpiState != DesktopVpnController.State.STOPPED ||
                                        byeDpiOperationPending
                                    ) {
                                        disconnectByeDpi()
                                    } else if (proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED ||
                                        proxyConnectionSnapshot.operationPending
                                    ) {
                                        policyRuntime.disconnect()
                                    } else {
                                        warpConnection.disconnect()
                                    }
                                },
                                onOpenManualEngineSettings = navigationState::openHomeEngineSettings,
                            ),
                        )
                        DesktopTab.Servers -> DesktopServersScreen(
                            modifier = Modifier.weight(1f),
                            selectedServerId = selectedDesktopServerId,
                            savedServerId = savedDesktopServerId,
                            preferencesError = desktopServerSelectionError,
                            onServerSelect = {
                                selectedDesktopServerId = it
                                desktopServerSelectionError = null
                            },
                            onSaveSelection = saveDesktopServerSelection,
                            onClearSelection = clearDesktopServerSelection,
                        )
                        DesktopTab.SplitTunnel -> DesktopRoutingScreen(
                            modifier = Modifier.weight(1f),
                            scrollState = splitTunnelScrollState,
                            state = routingEditor,
                            availableEngineIds = proxyConnectionSnapshot.liveEngineIds + configuredProxyEngineIds()
                                .filterNot {
                                    it == "singbox" &&
                                        "byedpi-singbox" in proxyConnectionSnapshot.liveEngineIds
                                },
                            ruleSets = ruleSetStore,
                            checker = remember(ruleSetStore) { DesktopRoutingValueChecker.bundled(ruleSetStore) },
                            runningProcesses = DesktopRunningProcesses::list,
                            selectedMode = userPreferences.splitTunnelMode,
                            onExport = { json ->
                                runCatching {
                                    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(json), null)
                                }.fold(
                                    onSuccess = { routingEditor.showMessage("JSON правил скопирован в буфер обмена.") },
                                    onFailure = {
                                        routingEditor.showMessage("Не удалось экспортировать правила маршрутизации.")
                                    },
                                )
                            },
                            error = splitTunnelError,
                            onModeChange = { mode ->
                                val updated = userPreferences.copy(splitTunnelMode = mode)
                                runCatching { preferencesStore.save(updated) }
                                    .onSuccess {
                                        userPreferences = updated
                                        splitTunnelError = null
                                    }
                                    .onFailure {
                                        splitTunnelError =
                                            "Не удалось сохранить режим раздельного туннелирования."
                                    }
                            },
                        )
                        DesktopTab.Settings -> if (settingsDestination == null) {
                            SettingsPage(
                                scrollState = settingsScrollState,
                                modifier = Modifier.weight(1f),
                                appearance = DesktopSettingsAppearance(
                                    appMode = appMode,
                                    onAppModeSelected = { selectedMode ->
                                        val updated = userPreferences.copy(appMode = selectedMode)
                                        runCatching { preferencesStore.save(updated) }
                                            .onSuccess {
                                                userPreferences = updated
                                                appMode = selectedMode
                                                profileSaveError = null
                                            }
                                            .onFailure {
                                                profileSaveError = "Не удалось сохранить режим интерфейса."
                                            }
                                    },
                                    languageTag = userPreferences.languageTag,
                                ),
                                manualEngineId = userPreferences.manualEngineId,
                                onManualEngineSelect = { engineId ->
                                    val updatedPreferences = userPreferences.copy(manualEngineId = engineId)
                                    runCatching { preferencesStore.save(updatedPreferences) }
                                        .onSuccess { userPreferences = updatedPreferences }
                                        .onFailure {
                                            profileSaveError =
                                                "Не удалось сохранить выбранный движок в настройках ПК."
                                        }
                                },
                                autoStartEnabled = userPreferences.autoConnect,
                                autoStartUnavailableReason = autoStartManager.availabilityError(),
                                autoStartError = autoStartError,
                                onAutoStartToggle = { enabled ->
                                    val previous = userPreferences
                                    runCatching {
                                        if (enabled) autoStartManager.enable() else autoStartManager.disable()
                                        val updated = previous.copy(autoConnect = enabled)
                                        preferencesStore.save(updated)
                                        updated
                                    }.onSuccess { updated ->
                                        userPreferences = updated
                                        autoStartError = null
                                    }.onFailure { failure ->
                                        runCatching {
                                            if (enabled) autoStartManager.disable() else autoStartManager.enable()
                                        }
                                        autoStartError =
                                            failure.message ?: "Не удалось сохранить настройку запуска при входе."
                                    }
                                },
                                networkSettings = DesktopNetworkSettings(
                                    dnsPresetId = userPreferences.dnsPresetId,
                                    ipv6 = DesktopIpv6Settings(
                                        enabled = userPreferences.ipv6Enabled,
                                        available = desktopIpv6Available(userPreferences.manualEngineId),
                                        onToggle = { enabled ->
                                            val updated = userPreferences.copy(ipv6Enabled = enabled)
                                            runCatching { preferencesStore.save(updated) }
                                                .onSuccess {
                                                    userPreferences = updated
                                                    profileSaveError = null
                                                }
                                                .onFailure { profileSaveError = "Не удалось сохранить настройку IPv6." }
                                        },
                                    ),
                                ),
                                preferencesError = profileSaveError,
                                onOpenServers = { navigationState.openTab(DesktopTab.Servers) },
                                onOpenSplitTunnel = { navigationState.openTab(DesktopTab.SplitTunnel) },
                                onNavigate = navigationState::openSettingsDestination,
                            )
                        } else if (settingsDestination == SettingsDestination.Singbox) {
                            SingboxProfileSettingsScreen(
                                modifier = Modifier.weight(1f),
                                scrollState = singboxSettingsScrollState,
                                profile = profile,
                                profileId = profileId,
                                savedProfileId = savedProfileId,
                                importError = singboxImportError,
                                preferencesError = profileSaveError,
                                connectionSnapshot = connectionSnapshot,
                                subscriptionState = SingboxSubscriptionState(
                                    subscriptions = subscriptionGroups,
                                    subscriptionStoreAvailable = loadedSubscriptionGroups.isSuccess,
                                    refreshingSubscriptionId = refreshingSubscriptionId,
                                    subscriptionError = subscriptionError,
                                    anotherSessionActive = warpSessionBusy ||
                                        byeDpiOperationPending ||
                                        byeDpiState != DesktopVpnController.State.STOPPED ||
                                        fptnSnapshot.operationPending ||
                                        fptnSnapshot.state != DesktopVpnController.State.STOPPED,
                                ),
                                subscriptionActions = SingboxSubscriptionActions(
                                    onAddSubscription = addSubscription,
                                    onEditSubscription = editSubscription,
                                    onRefreshSubscription = { id -> refreshSubscription(id, null) },
                                    onRefreshAllSubscriptions = refreshAllSubscriptions,
                                    onRemoveSubscription = removeSubscription,
                                    onMoveSubscription = moveSubscription,
                                    onAllowInsecureTlsRetry = allowInsecureTlsRetry,
                                    onDisableInsecureTls = disableInsecureTls,
                                    onToggleAutoUpdate = toggleSubscriptionAutoUpdate,
                                ),
                                selection = SingboxSubscriptionSelection(
                                    selectedSubscriptionProfileId = selectedSubscriptionProfileId,
                                    chainProfileIds = userPreferences.singboxChainProfileIds,
                                    onChainProfileToggle = { profileId, enabled ->
                                        val ids = if (enabled) {
                                            (userPreferences.singboxChainProfileIds + profileId).distinct()
                                        } else {
                                            userPreferences.singboxChainProfileIds.filterNot { it == profileId }
                                        }
                                        val updated = userPreferences.copy(singboxChainProfileIds = ids)
                                        runCatching { preferencesStore.save(updated) }
                                            .onSuccess {
                                                userPreferences = updated
                                                profileSaveError = null
                                            }
                                            .onFailure { profileSaveError = "Не удалось сохранить цепочку sing-box." }
                                    },
                                    sortSubscriptionProfilesByName = userPreferences.singboxSortByName,
                                    onSubscriptionProfileSortChanged = setSubscriptionProfileSortByName,
                                    onSelectSubscriptionProfile = selectSubscriptionProfile,
                                ),
                                onSelectImportedProfile = { importedProfile ->
                                    profile = importedProfile
                                    singboxImportError = null
                                    profileError = null
                                    profileSaveError = null
                                    subscriptionError = null
                                },
                                onImport = importSingboxProfile,
                                onSaveSelection = saveSingboxProfileSelection,
                            )
                        } else if (settingsDestination == SettingsDestination.Dns) {
                            DesktopDnsSettingsScreen(
                                modifier = Modifier.weight(1f),
                                settings = desktopDnsSettings,
                                preferencesError = profileSaveError,
                            )
                        } else if (settingsDestination == SettingsDestination.Fptn) {
                            FptnDesktopSettingsScreen(
                                modifier = Modifier.weight(1f),
                                scrollState = fptnSettingsScrollState,
                                servers = fptnToken?.servers.orEmpty(),
                                selectedServer = selectedFptnServer,
                                sniEditorState = FptnSniEditorUiState(fptnSni, fptnSniDraft, fptnSniError),
                                sniEditorActions = FptnSniEditorUiActions(
                                    onChange = updateFptnSniDraft,
                                    onSave = saveFptnSni,
                                    onReset = resetFptnSni,
                                ),
                                state = fptnSnapshot.state,
                                operationPending = fptnSnapshot.operationPending,
                                failure = fptnServerPreferenceError ?: fptnSnapshot.errorMessage,
                                importError = fptnImportError,
                                onImport = importFptnToken,
                                onSelectServer = selectFptnServer,
                                onConnect = connectFptn,
                                onDisconnect = disconnectFptn,
                            )
                        } else if (settingsDestination == SettingsDestination.ByeDpi) {
                            val policyByeDpiSession = proxyConnectionSnapshot.engineId == "byedpi-singbox"
                            val byeDpiScreenState =
                                if (policyByeDpiSession) proxyConnectionSnapshot.state else byeDpiState
                            ByeDpiDesktopSettingsScreen(
                                modifier = Modifier.weight(1f),
                                available = byeDpiCapabilities.availableForFullTunnel,
                                unavailableReason = byeDpiCapabilities.reason,
                                state = byeDpiScreenState,
                                failure =
                                if (policyByeDpiSession) proxyConnectionSnapshot.errorMessage else byeDpiFailure,
                                operationPending = byeDpiOperationPending || proxyConnectionSnapshot.operationPending,
                                settings = byeDpiSettings,
                                settingsError = byeDpiSettingsError,
                                settingsEditable = byeDpiScreenState == DesktopVpnController.State.STOPPED &&
                                    !byeDpiOperationPending &&
                                    !proxyConnectionSnapshot.operationPending,
                                onSaveSettings = { candidate ->
                                    runCatching { byeDpiSettingsStore.save(candidate) }
                                        .onSuccess {
                                            byeDpiSettings = candidate
                                            byeDpiSettingsError = null
                                        }
                                        .onFailure {
                                            byeDpiSettingsError = it.message ?: "Не удалось сохранить параметры ByeDPI."
                                        }
                                },
                                onConnect = connectByeDpi,
                                onDisconnect = disconnectByeDpi,
                            )
                        } else if (settingsDestination == SettingsDestination.Warp) {
                            DesktopWarpTransportToggle(
                                selected = DesktopWarpTransport.WIREGUARD,
                                onSelect = { transport ->
                                    settingsDestination = desktopHomeEngineSettingsDestination(transport.engine.name)
                                    val engineId =
                                        desktopWarpTransportManualEngine(userPreferences.manualEngineId, transport)
                                    if (engineId != userPreferences.manualEngineId) {
                                        val updated = userPreferences.copy(manualEngineId = engineId)
                                        runCatching { preferencesStore.save(updated) }
                                            .onSuccess { userPreferences = updated }
                                            .onFailure {
                                                profileSaveError =
                                                    "Не удалось сохранить выбранный движок в настройках ПК."
                                            }
                                    }
                                },
                            )
                            WarpProfileSettingsScreen(
                                runtimeSupport = warpRuntimeSupport,
                                modifier = Modifier.weight(1f),
                                scrollState = warpSettingsScrollState,
                                profiles = warpProfiles,
                                selectedProfileId = selectedWarpProfileId,
                                importError = warpProfileError,
                                connectionSnapshot = warpConnectionSnapshot,
                                registrationInProgress = warpRegistrationInProgress,
                                registrationProgress = warpRegistrationProgress,
                                registrationCurrent = warpRegistrationCurrent,
                                registrationTotal = warpRegistrationTotal,
                                cooldownRemainingMs = warpCooldownRemainingMs,
                                actions = WarpProfileActions(
                                    onGenerate = generateWarpProfile,
                                    onCancelGenerate = cancelWarpProfileGeneration,
                                    onImport = importWarpProfile,
                                    onConnect = {
                                        val attempt = startDesktopEngine(DesktopEngineOption.WARP.name)
                                        attempt.whenComplete { result, failure ->
                                            SwingUtilities.invokeLater {
                                                warpConnectionSnapshot = warpConnection.snapshot()
                                                warpProfileError = when {
                                                    failure != null ->
                                                        failure.message
                                                            ?: "Не удалось безопасно подключить WARP."
                                                    result is DesktopEngineStartOutcome.Started -> null
                                                    result == DesktopEngineStartOutcome.Cancelled -> null
                                                    result is DesktopEngineStartOutcome.Failed -> result.message
                                                    result == DesktopEngineStartOutcome.Rejected ->
                                                        "Другое переключение уже выполняется."
                                                    else -> "Не удалось подключить WARP."
                                                }
                                            }
                                        }
                                    },
                                    onDisconnect = {
                                        cancelDesktopIpMetadataLookup()
                                        if (proxyConnectionSnapshot.engineId == "warp") {
                                            policyRuntime.disconnect()
                                        } else {
                                            warpConnection.disconnect()
                                        }
                                    },
                                    onCreateCopy = createWarpProfileCopy,
                                    onSelect = saveWarpProfileSelection,
                                    onRename = renameWarpProfile,
                                    onEdit = editWarpProfile,
                                    onDelete = deleteWarpProfile,
                                ),
                            )
                        } else if (settingsDestination == SettingsDestination.AutoMode) {
                            DesktopAutoModeSettingsScreen(
                                modifier = Modifier.weight(1f),
                                priority = userPreferences.engineAutoPriority,
                                manualEngineId = userPreferences.manualEngineId,
                                urNetworkTermsAccepted = userPreferences.urNetworkTermsAccepted,
                                onEnableUrNetworkAuto = if (
                                    desktopEngineSupported(DesktopEngineOption.URNETWORK.name) &&
                                    !autoConnectPending &&
                                    activeEngineId == null
                                ) {
                                    {
                                        val priority = userPreferences.engineAutoPriority
                                        val warpIndex = priority.indexOf(DesktopEngineOption.WARP.name)
                                        val fallback = DesktopEngineOption.URNETWORK.name
                                        val updated = userPreferences.copy(
                                            manualEngineId = null,
                                            urNetworkTermsAccepted = true,
                                            engineAutoPriority = if (warpIndex >= 0 && fallback !in priority) {
                                                priority.toMutableList().apply { add(warpIndex + 1, fallback) }
                                            } else {
                                                priority
                                            },
                                        )
                                        runCatching { preferencesStore.save(updated) }
                                            .onSuccess { userPreferences = updated }
                                            .isSuccess
                                    }
                                } else {
                                    null
                                },
                                proxyChainEnabled = userPreferences.desktopProxyChainEnabled,
                                onProxyChainEnabledChange = { enabled ->
                                    val updated = userPreferences.copy(desktopProxyChainEnabled = enabled)
                                    runCatching { preferencesStore.save(updated) }
                                        .onSuccess { userPreferences = updated }
                                        .onFailure { profileSaveError = "Не удалось сохранить настройку цепочки." }
                                },
                                onMove = { engineId, delta ->
                                    val current = userPreferences.engineAutoPriority
                                    val index = current.indexOf(engineId)
                                    val target = index + delta
                                    if (index >= 0 && target in current.indices) {
                                        val reordered = current.toMutableList().apply {
                                            add(target, removeAt(index))
                                        }
                                        val updatedPreferences = userPreferences.copy(engineAutoPriority = reordered)
                                        runCatching { preferencesStore.save(updatedPreferences) }
                                            .onSuccess { userPreferences = updatedPreferences }
                                            .onFailure {
                                                profileSaveError = "Не удалось сохранить порядок Auto-режима."
                                            }
                                    }
                                },
                            )
                        } else if (settingsDestination == SettingsDestination.Opera) {
                            DesktopOperaSettingsScreen(
                                modifier = Modifier.weight(1f),
                                scrollState = operaSettingsScrollState,
                                region = userPreferences.operaRegion,
                                selection = userPreferences.operaSelection,
                                serverAddress = userPreferences.operaServerAddress,
                                serverList = operaServerList,
                                autoEnabled = DesktopEngineOption.OPERA.name in userPreferences.engineAutoPriority,
                                saveError = profileSaveError,
                                onCheckServers = checkOperaServers,
                                onAutoEnabledChange = { enabled ->
                                    val priority = if (enabled) {
                                        (userPreferences.engineAutoPriority + DesktopEngineOption.OPERA.name).distinct()
                                    } else {
                                        userPreferences.engineAutoPriority
                                            .filterNot { it == DesktopEngineOption.OPERA.name }
                                            .ifEmpty { DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY }
                                    }
                                    val updatedPreferences = userPreferences.copy(engineAutoPriority = priority)
                                    runCatching { preferencesStore.save(updatedPreferences) }
                                        .onSuccess { userPreferences = updatedPreferences }
                                        .onFailure { profileSaveError = "Не удалось сохранить Auto-приоритет Opera." }
                                },
                                onSave = { region, selection, address ->
                                    val updatedPreferences = userPreferences.copy(
                                        operaRegion = region,
                                        operaSelection = selection,
                                        operaServerAddress = address,
                                    )
                                    val save = runCatching { preferencesStore.save(updatedPreferences) }
                                    if (save.isSuccess) {
                                        userPreferences = updatedPreferences
                                        profileSaveError = null
                                        true
                                    } else {
                                        profileSaveError = "Не удалось сохранить настройки Opera Proxy."
                                        false
                                    }
                                },
                            )
                        } else if (settingsDestination == SettingsDestination.Masque) {
                            DesktopWarpTransportToggle(
                                selected = DesktopWarpTransport.MASQUE,
                                onSelect = { transport ->
                                    settingsDestination = desktopHomeEngineSettingsDestination(transport.engine.name)
                                    val engineId =
                                        desktopWarpTransportManualEngine(userPreferences.manualEngineId, transport)
                                    if (engineId != userPreferences.manualEngineId) {
                                        val updated = userPreferences.copy(manualEngineId = engineId)
                                        runCatching { preferencesStore.save(updated) }
                                            .onSuccess { userPreferences = updated }
                                            .onFailure {
                                                profileSaveError =
                                                    "Не удалось сохранить выбранный движок в настройках ПК."
                                            }
                                    }
                                },
                            )
                            DesktopMasqueSettingsScreen(
                                modifier = Modifier.weight(1f),
                                scrollState = masqueSettingsScrollState,
                                registered = masqueSettings.profile != null,
                                transport = masqueSettings.transport,
                                autoEnabled = DesktopEngineOption.MASQUE.name in userPreferences.engineAutoPriority,
                                canClear = masqueSettings.profile != null || masqueError != null,
                                active = proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED ||
                                    proxyConnectionSnapshot.operationPending,
                                busy = masqueBusy,
                                error = masqueError,
                                onRegister = registerMasqueProfile,
                                onClear = clearMasqueProfile,
                                onTransport = saveMasqueTransport,
                                onAutoEnabled = setMasqueAutoEnabled,
                            )
                        } else if (settingsDestination == SettingsDestination.GfVpn) {
                            DesktopGfVpnSettingsScreen(
                                modifier = Modifier.weight(1f),
                                scrollState = gfVpnSettingsScrollState,
                                settings = gfVpnSettings,
                                nodes = gfVpnNodes,
                                latencies = gfVpnLatencies,
                                autoEnabled = DesktopEngineOption.GFVPN.name in userPreferences.engineAutoPriority,
                                message = gfVpnMessage ?: GfVpnV2Runtime.UNSUPPORTED_MESSAGE
                                    .takeUnless { gfVpnController.supported },
                                error = gfVpnError ?: proxyConnectionSnapshot.errorMessage
                                    .takeIf { gfVpnSessionActive },
                                busy = gfVpnBusy,
                                state = gfVpnConnectionState,
                                operationPending = gfVpnOperationPending,
                                actions = DesktopGfVpnActions(
                                    onSave = saveGfVpnSettings,
                                    onRefresh = refreshGfVpn,
                                    onMeasure = measureGfVpn,
                                    onSelect = selectGfVpnNode,
                                    onAutoEnabled = setGfVpnAutoEnabled,
                                    onConnect = connectGfVpn,
                                    onDisconnect = disconnectMasterDns,
                                ),
                            )
                        } else if (settingsDestination == SettingsDestination.MasterDns) {
                            DesktopMasterDnsSettingsScreen(
                                modifier = Modifier.weight(1f),
                                scrollState = masterDnsSettingsScrollState,
                                configToml = masterDnsConfig.configToml,
                                resolvers = masterDnsConfig.resolvers,
                                autoEnabled = DesktopEngineOption.MASTERDNS.name in userPreferences.engineAutoPriority,
                                error = masterDnsError ?: proxyConnectionSnapshot.errorMessage
                                    .takeIf { masterDnsSessionActive },
                                state = masterDnsConnectionState,
                                operationPending = masterDnsOperationPending,
                                onSave = saveMasterDnsConfig,
                                onAutoEnabled = setMasterDnsAutoEnabled,
                                onConnect = connectMasterDns,
                                onDisconnect = disconnectMasterDns,
                            )
                        } else if (settingsDestination == SettingsDestination.Logs) {
                            DesktopLogsScreen(
                                modifier = Modifier.weight(1f),
                                entries = desktopLogEntries,
                                error = desktopLogError,
                                actionMessage = desktopLogActionMessage,
                                logLocation = desktopLogStore.location().toString(),
                                onRefresh = refreshDesktopLogs,
                                onClear = clearDesktopLogs,
                                onCopy = { text ->
                                    runCatching {
                                        Toolkit.getDefaultToolkit().systemClipboard
                                            .setContents(StringSelection(text), null)
                                    }.onSuccess {
                                        desktopLogActionMessage = "Журнал скопирован в буфер обмена."
                                    }.onFailure {
                                        desktopLogActionMessage = "Не удалось скопировать журнал."
                                    }
                                },
                                onExport = { text ->
                                    chooseDesktopLogExportFile()?.let { target ->
                                        runCatching { DesktopLogExport.write(target.toPath(), text) }
                                            .onSuccess { desktopLogActionMessage = "Файл журнала сохранён." }
                                            .onFailure {
                                                desktopLogActionMessage = "Не удалось сохранить файл журнала."
                                            }
                                    }
                                },
                            )
                        } else if (settingsDestination == SettingsDestination.TrafficStats) {
                            DesktopTrafficStatsScreen(
                                modifier = Modifier.weight(1f),
                                listState = trafficStatsListState,
                                sessions = desktopTrafficSessions,
                                liveEngineId = when {
                                    connectionSnapshot.state ==
                                        DesktopVpnController.State.ACTIVE_UNVERIFIED ||
                                        connectionSnapshot.state == DesktopVpnController.State.VERIFIED -> "SINGBOX"
                                    warpConnectionSnapshot.state ==
                                        DesktopWarpConnection.State.ACTIVE_UNVERIFIED ||
                                        warpConnectionSnapshot.state == DesktopWarpConnection.State.VERIFIED -> "WARP"
                                    proxyConnectionSnapshot.state ==
                                        DesktopVpnController.State.ACTIVE_UNVERIFIED ||
                                        proxyConnectionSnapshot.state == DesktopVpnController.State.VERIFIED ->
                                        proxyConnectionSnapshot.engineId ?: "PROXY"
                                    byeDpiState == DesktopVpnController.State.ACTIVE_UNVERIFIED ||
                                        byeDpiState == DesktopVpnController.State.VERIFIED -> "BYEDPI"
                                    fptnSnapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED ||
                                        fptnSnapshot.state == DesktopVpnController.State.VERIFIED -> "FPTN"
                                    else -> null
                                },
                                liveWarpSnapshot = warpConnectionSnapshot,
                                error = desktopTrafficStatsError,
                                onDeleteSession = deleteDesktopTrafficSession,
                                onClearSessions = clearDesktopTrafficSessions,
                            )
                        } else if (settingsDestination == SettingsDestination.About) {
                            DesktopAboutScreen(modifier = Modifier.weight(1f))
                        } else if (settingsDestination == SettingsDestination.Urnetwork) {
                            UrnetworkDesktopSettingsScreen(
                                modifier = Modifier.weight(1f),
                                termsAccepted = userPreferences.urNetworkTermsAccepted,
                                connection = urNetworkSnapshot,
                                runtimeSupported = UrnetworkDesktopHostAdapter.isSupportedPlatform(),
                                onAcceptTerms = {
                                    val updated = userPreferences.copy(urNetworkTermsAccepted = true)
                                    runCatching { preferencesStore.save(updated) }
                                        .map {
                                            userPreferences = updated
                                            true
                                        }
                                        .getOrDefault(false)
                                },
                            )
                        } else if (settingsDestination == SettingsDestination.Backup) {
                            DesktopBackupScreen(
                                modifier = Modifier.weight(1f),
                                message = desktopBackupMessage,
                                busy = desktopBackupBusy,
                                onExport = exportDesktopBackup,
                                onImport = importDesktopBackup,
                            )
                        } else if (settingsDestination == SettingsDestination.Language) {
                            DesktopLanguageScreen(
                                modifier = Modifier.weight(1f),
                                currentTag = userPreferences.languageTag,
                                saveError = profileSaveError,
                                onSelect = { tag ->
                                    val updated = userPreferences.copy(languageTag = tag)
                                    runCatching { preferencesStore.save(updated) }
                                        .onSuccess {
                                            userPreferences = updated
                                            profileSaveError = null
                                        }
                                        .onFailure { profileSaveError = "Не удалось сохранить язык интерфейса." }
                                },
                            )
                        } else {
                            SettingsDestinationPage(
                                destination = requireNotNull(settingsDestination),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    if (selectedTab == DesktopTab.Home) {
                        DesktopDock(
                            mode = appMode,
                            selectedTab = selectedTab,
                            onSelected = { navigationState.selectDockTab(it, userPreferences.manualEngineId) },
                        )
                    }
                }
                handoverPrompt?.let { prompt ->
                    AlertDialog(
                        onDismissRequest = {
                            if (!handoverRetryInProgress) handoverPrompt = null
                        },
                        title = {
                            Text(desktopRouteConflictTitle(prompt))
                        },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(desktopRouteConflictInstructions(prompt))
                                handoverRetryError?.let {
                                    Text(it, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        },
                        confirmButton = {
                            Button(
                                enabled = !handoverRetryInProgress,
                                onClick = {
                                    handoverRetryInProgress = true
                                    handoverRetryError = null
                                    startDesktopEngineAttempt(prompt.engineId, true).whenComplete { result, failure ->
                                        SwingUtilities.invokeLater {
                                            handoverRetryInProgress = false
                                            when {
                                                result == DesktopEngineStartOutcome.Started -> {
                                                    handoverPrompt = null
                                                    handoverRetryError = null
                                                }
                                                failure != null ->
                                                    handoverRetryError =
                                                        failure.message ?: "Не удалось повторить подключение."
                                                result is DesktopEngineStartOutcome.Failed ->
                                                    handoverRetryError = result.message
                                                result == DesktopEngineStartOutcome.Cancelled ->
                                                    handoverRetryError = "Подключение отменено."
                                                else -> handoverRetryError = "Не удалось запустить выбранный движок."
                                            }
                                        }
                                    }
                                },
                            ) {
                                Text(if (handoverRetryInProgress) "Подключение…" else "Отключить и продолжить")
                            }
                        },
                        dismissButton = {
                            TextButton(
                                enabled = !handoverRetryInProgress,
                                onClick = { handoverPrompt = null },
                            ) { Text("Оставить как есть") }
                        },
                    )
                }
            }
        }
    }
}
