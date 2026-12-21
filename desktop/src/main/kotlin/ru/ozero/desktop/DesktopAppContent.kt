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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
import ru.ozero.desktop.settings.DesktopLogStore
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
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.FptnDesktopSettingsScreen
import ru.ozero.desktop.settings.FptnSniEditorUiActions
import ru.ozero.desktop.settings.FptnSniEditorUiState
import ru.ozero.desktop.settings.FptnTokenActions
import ru.ozero.desktop.settings.SingboxProfileSettingsScreen
import ru.ozero.desktop.settings.SingboxSubscriptionActions
import ru.ozero.desktop.settings.SingboxSubscriptionSelection
import ru.ozero.desktop.settings.SingboxSubscriptionState
import ru.ozero.desktop.settings.UrnetworkDesktopSettingsScreen
import ru.ozero.desktop.settings.WarpProfileActions
import ru.ozero.desktop.settings.WarpProfileSettingsScreen
import ru.ozero.desktop.settings.resolveDesktopWarpProfile
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.core.cancelCurrentKaringHandover
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.desktopRouteConflictInstructions
import ru.ozero.desktop.vpn.core.desktopRouteConflictTitle

private fun DesktopAppState.cancelHomeConnect(access: DesktopHomeAccess) {
    clearHomeSwitch()
    cancelDesktopIpMetadataLookup()
    val cancelled = when {
        autoConnectPending -> autoConnectCoordinator.cancel()
        cancelCurrentKaringHandover() -> true
        access == DesktopHomeAccess.Checking -> policyRuntime.cancelConnect()
        engineSwitch.cancelDuringCleanup() -> true
        proxyConnectionSnapshot.operationPending &&
            !proxyConnectionSnapshot.disconnecting ->
            when (proxyConnectionSnapshot.engineId) {
                "warp" -> cancelEngineStart(DesktopEngineOption.WARP.name)
                "fptn" -> cancelEngineStart(DesktopEngineOption.FPTN.name)
                "byedpi-singbox" -> policyRuntime.cancelConnect()
                "urnetwork" -> cancelEngineStart(DesktopEngineOption.URNETWORK.name)
                else -> cancelEngineStart(DesktopEngineOption.SINGBOX.name)
            }
        warpRegistrationInProgress -> cancelWarpConnect()
        warpConnectionSnapshot.operationPending -> warpConnection.cancelConnect()
        fptnSnapshot.operationPending -> fptnConnection.cancelConnect()
        byeDpiOperationPending -> cancelEngineStart(DesktopEngineOption.BYEDPI.name)
        urNetworkSnapshot.state == UrnetworkDesktopConnection.State.STARTING ->
            cancelEngineStart(DesktopEngineOption.URNETWORK.name)
        connectionSnapshot.operationPending -> connection.cancelConnect()
        else -> false
    }
    if (!cancelled) {
        profileError =
            "Подключение уже завершилось; проверьте состояние соединения."
        recordDesktopEvent(DesktopLogStore.Level.WARN, "Connection", checkNotNull(profileError))
    }
}

internal fun DesktopAppState.disconnectHomeOther() {
    cancelHomeSwitch()
    cancelDesktopIpMetadataLookup()
    val owner = policyRuntime.snapshot().engineId ?: proxyConnectionSnapshot.engineId
    if (owner == "fptn") {
        disconnectFptn()
    } else if (owner != null) {
        policyRuntime.disconnectIfOwnedBy(owner)
    } else if (urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED) {
        coroutineScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { urNetworkConnection.disconnect() }
            }.onFailure {
                recordDesktopFailure("URnetwork", "Disconnect failed", it)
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
}

internal fun DesktopAppState.homeOtherSession(): DesktopHomeOtherSession {
    val proxy = proxyConnectionSnapshot
    val pending = fptnSnapshot.operationPending ||
        byeDpiOperationPending ||
        warpConnectionSnapshot.operationPending ||
        proxy.operationPending ||
        autoConnectPending ||
        urNetworkSnapshot.state in setOf(
            UrnetworkDesktopConnection.State.STARTING,
            UrnetworkDesktopConnection.State.STOPPING,
        )
    fun session(label: String, state: DesktopVpnController.State) =
        DesktopHomeOtherSession(active = true, label = label, state = state, operationPending = pending)

    return when {
        autoConnectPending ->
            session(desktopEngineLogLabel(userPreferences.manualEngineId), DesktopVpnController.State.STARTING)
        urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED ->
            session("URnetwork", urNetworkSnapshot.state.toVpnControllerState())
        fptnSnapshot.state != DesktopVpnController.State.STOPPED || fptnSnapshot.operationPending ->
            session("FPTN", fptnSnapshot.state)
        byeDpiState != DesktopVpnController.State.STOPPED || byeDpiOperationPending ->
            session("ByeDPI", byeDpiState)
        proxy.operationPending || proxy.state != DesktopVpnController.State.STOPPED ->
            session(if (warpSessionBusy) "WARP" else proxy.engineId ?: "Proxy", proxy.state)
        warpSessionBusy -> session("WARP", warpConnectionSnapshot.state.toVpnControllerState())
        else -> DesktopHomeOtherSession(false, null, DesktopVpnController.State.STOPPED, pending)
    }
}

private fun DesktopAppState.savePreferenceChange(updated: DesktopUserPreferences, error: String): Boolean =
    runCatching { preferencesStore.save(updated) }
        .onSuccess {
            userPreferences = updated
            profileSaveError = null
        }
        .onFailure { profileSaveError = error }
        .isSuccess

private fun DesktopAppState.saveManualEngine(engineId: String?) = savePreferenceChange(
    userPreferences.copy(manualEngineId = engineId),
    "Не удалось сохранить выбранный движок в настройках ПК.",
)

internal fun DesktopAppState.selectManualEngine(
    engineId: String?,
    startSwitch: () -> Unit = { connectDesktopEngine() },
): Boolean {
    val previous = userPreferences.manualEngineId
    val other = homeOtherSession()
    val state = if (other.active) other.state else connectionSnapshot.state
    if (!saveManualEngine(engineId)) return false
    if (engineId != previous) {
        homeDismissedFailure = state == DesktopVpnController.State.FAILED ||
            warpConnectionSnapshot.state == DesktopWarpConnection.State.FAILED
    }
    warpConnection.clearRecoverableFailure()
    profileError = null
    warpProfileError = null
    if (engineId == previous) return true
    val target = homeSelectionSwitchTarget(previous, engineId, state)
    requestHomeSelectionSwitch(engineId, previous, target, startSwitch)
    return true
}

private fun DesktopAppState.homeSelectionSwitchTarget(
    previous: String?,
    engineId: String?,
    state: DesktopVpnController.State,
): String? {
    val running = state in setOf(
        DesktopVpnController.State.STARTING,
        DesktopVpnController.State.ACTIVE_UNVERIFIED,
        DesktopVpnController.State.VERIFIED,
    )
    val target = homeSwitchTarget(
        previous, engineId, activeEngineId, running, userPreferences.engineAutoPriority,
    ) { candidate ->
        desktopEngineAvailable(candidate) &&
            (engineId != null || candidate != DesktopEngineOption.URNETWORK.name ||
                userPreferences.urNetworkTermsAccepted)
    }
    return target?.takeUnless {
        it == DesktopEngineOption.WARP.name && resolveDesktopWarpProfile(warpProfiles, preferredWarpProfileId) == null
    }
}

private fun DesktopAppState.clearHomeSwitch() {
    homeSwitchQueued = false
    homeSwitchSelection = null
}

private fun DesktopAppState.cancelHomeSwitch() {
    val switching = homeSwitchSelection != null
    clearHomeSwitch()
    if (switching && autoConnectPending) autoConnectCoordinator.cancel()
}

private fun DesktopAppState.requestHomeSelectionSwitch(
    engineId: String?,
    previous: String?,
    target: String?,
    startSwitch: () -> Unit,
) {
    if (target == null) {
        cancelHomeSwitch()
        return
    }
    if (homeSwitchQueued) {
        homeSwitchSelection = DesktopHomeSwitchSelection(engineId, homeSwitchSelection?.from)
        return
    }
    homeSwitchSelection = DesktopHomeSwitchSelection(engineId, activeEngineId ?: previous)
    if (autoConnectPending) {
        homeSwitchQueued = autoConnectCoordinator.cancel()
        if (!homeSwitchQueued) clearHomeSwitch()
        return
    }
    startSwitch()
    if (!autoConnectPending) clearHomeSwitch()
}

private fun DesktopAppState.homePageActions(access: DesktopHomeAccess) = DesktopHomePageActions(
    onAutoConnectHandled = { autoConnectStartupHandled = true },
    onAutoConnectUnavailable = {
        autoStartError =
            "Автоподключение не выполнено: настройте выбранный движок и его профиль."
    },
    onManualEngineSelect = { selectManualEngine(it) },
    onCancelConnect = { cancelHomeConnect(access) },
    onConnect = {
        homeDismissedFailure = false
        connectDesktopEngine()
    },
    onAutoConnect = {
        homeDismissedFailure = false
        autoConnectDesktopEngine()
    },
    onDisconnect = {
        cancelHomeSwitch()
        cancelDesktopIpMetadataLookup()
        policyRuntime.disconnect()
    },
    onDisconnectOther = { disconnectHomeOther() },
    onOpenManualEngineSettings = navigationState::openHomeEngineSettings,
)

internal fun DesktopAppState.homeModel(
    access: DesktopHomeAccess,
    policyResult: LinuxPolicyProbeResult?,
): DesktopHomePageModel {
    // Detailed failures are recorded by the connection monitor. The home only presents state.
    val connection = connectionSnapshot.copy(errorMessage = null)
    val warp = warpConnectionSnapshot.copy(
        errorMessage = warpConnectionSnapshot.errorMessage.takeIf {
            warpConnectionSnapshot.state == DesktopWarpConnection.State.FAILED && !homeDismissedFailure
        },
    )
    val rawOther = homeOtherSession()
    val dismissedFailure = homeDismissedFailure &&
        (if (rawOther.active) rawOther.state else connection.state) == DesktopVpnController.State.FAILED &&
        !(if (rawOther.active) rawOther.operationPending else connection.operationPending)
    val other = rawOther.let {
        val dismissed = dismissedFailure && it.state == DesktopVpnController.State.FAILED
        val warpStopped = warp.state == DesktopWarpConnection.State.STOPPED &&
            !warp.operationPending && !warp.sessionPresent
        val stoppedWarp = it.label == "WARP" && warpStopped
        if (dismissed || stoppedWarp) {
            DesktopHomeOtherSession(false, null, DesktopVpnController.State.STOPPED, false)
        } else {
            it
        }
    }
    val dismissedConnection = dismissedFailure && connection.state == DesktopVpnController.State.FAILED
    val visibleConnection = if (dismissedConnection) {
        connection.copy(state = DesktopVpnController.State.STOPPED, errorMessage = null)
    } else {
        connection
    }
    val runtime = activeEngineId.takeUnless { dismissedFailure }
    return DesktopHomePageModel(
        profileError = profileError,
        session = DesktopHomePageSession(
            connection = DesktopHomePageConnection(
                snapshot = visibleConnection,
                activeProxyEndpoint = proxyConnectionSnapshot.activeProxyEndpoint.takeUnless { dismissedFailure },
                ipMetadata = desktopHomeIpMetadata(
                    access,
                    runtime,
                    policyResult,
                    desktopConnectionIpMetadata,
                ),
            ),
            warpSnapshot = warp,
            otherSession = other,
            liveTraffic = liveTraffic,
            access = access,
            switching = homeSwitchSelection != null,
            switchingFrom = homeSwitchSelection?.from,
        ),
        controls = DesktopHomePageControls(
            manualEngineId = userPreferences.manualEngineId,
            uiSelectedEngineId = if (homeSwitchSelection != null) {
                homeSwitchSelection?.engineId
            } else {
                desktopHomeSelectedEngine(
                    userPreferences.manualEngineId,
                    runtime,
                    if (other.active) other.state else visibleConnection.state,
                )
            },
            engineAutoPriority = userPreferences.engineAutoPriority,
            supportedEngineIds = supportedEngineIds,
            selectedEngineAvailable = !awaitingWarp &&
                (
                    userPreferences.manualEngineId?.let(desktopEngineAvailable)
                        ?: userPreferences.engineAutoPriority.any(desktopEngineAvailable)
                    ),
            selectedEngineSupported = userPreferences.manualEngineId
                ?.let(desktopEngineSupported) == true,
        ),
        autoConnectAtLaunch = autoConnectAtLaunch && !autoConnectStartupHandled && !awaitingWarp,
        showCancelConnect = homeShowsCancel(access),
    )
}

internal fun DesktopAppState.homeShowsCancel(access: DesktopHomeAccess): Boolean {
    return autoConnectPending ||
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
        urNetworkSnapshot.state == UrnetworkDesktopConnection.State.STARTING
}

@Composable
internal fun DesktopAppState.DesktopAppContent() {
    DesktopVpnTakeoverEffect()
    OzeroDesktopTheme(languageTag = DesktopStrings.resolveTag(userPreferences.languageTag)) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = OzeroDesktopPalette.Bg0,
        ) {
            if (onboarding) {
                DesktopOnboardingScreen(
                    importBusy = desktopBackupBusy,
                    importMessage = desktopBackupMessage,
                    onImport = importDesktopBackup,
                    onComplete = {
                        runCatching { preferencesStore.save(userPreferences) }
                            .onSuccess { onboarding = false }.isSuccess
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
            LaunchedEffect(
                homeDismissedFailure,
                connectionSnapshot.state,
                proxyConnectionSnapshot.state,
                warpConnectionSnapshot.state,
                fptnSnapshot.state,
                byeDpiState,
                urNetworkSnapshot.state,
            ) {
                val failed = connectionSnapshot.state == DesktopVpnController.State.FAILED ||
                    proxyConnectionSnapshot.state == DesktopVpnController.State.FAILED ||
                    warpConnectionSnapshot.state == DesktopWarpConnection.State.FAILED ||
                    fptnSnapshot.state == DesktopVpnController.State.FAILED ||
                    byeDpiState == DesktopVpnController.State.FAILED ||
                    urNetworkSnapshot.state == UrnetworkDesktopConnection.State.FAILED
                if (!failed) homeDismissedFailure = false
            }
            val access = desktopHomeAccess(proxyConnectionSnapshot, byeDpiState, policyProbe != null, policyResult)
                .let { if (homeDismissedFailure && it == DesktopHomeAccess.Failed) DesktopHomeAccess.Standard else it }
            val home = homeModel(access, policyResult)
            val actions = homePageActions(access)
            LocalDesktopTray.current?.let { host ->
                DesktopTray(host, home.powerAction(), actions)
            }
            DesktopHomeSessionContent(access, home, actions)
        }
    }
}

@Composable
private fun DesktopAppState.DesktopHomeSessionContent(
    access: DesktopHomeAccess,
    home: DesktopHomePageModel,
    actions: DesktopHomePageActions,
) {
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
            val warpPage = selectedTab == DesktopTab.Settings && settingsDestination == SettingsDestination.Warp
            if (selectedTab != DesktopTab.Home && !warpPage) {
                DesktopHeader(
                    title = desktopScreenTitle(selectedTab, settingsDestination),
                    onBack = navigationState::back,
                )
            }
            when (selectedTab) {
                DesktopTab.Home -> HomePage(Modifier.weight(1f), home, actions)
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
                DesktopTab.SplitTunnel -> AppSplitTunnel(Modifier.weight(1f))
                DesktopTab.Settings -> AppSettings(Modifier.weight(1f))
            }
            if (selectedTab == DesktopTab.Home) {
                DesktopDock(
                    selectedTab = selectedTab,
                    onSelected = { navigationState.selectDockTab(it, home.controls.uiSelectedEngineId) },
                )
            }
        }
        HandoverPromptDialog()
    }
}

@Composable
private fun DesktopAppState.AppSettings(modifier: Modifier) {
    if (settingsDestination == null) {
        AppSettingsOverview(modifier)
    } else if (settingsDestination == SettingsDestination.Singbox) {
        AppSettingsSingbox(modifier)
    } else if (settingsDestination == SettingsDestination.Dns) {
        DesktopDnsSettingsScreen(
            modifier = modifier,
            settings = desktopDnsSettings,
            preferencesError = profileSaveError,
        )
    } else if (settingsDestination == SettingsDestination.Fptn) {
        AppSettingsFptn(modifier)
    } else if (settingsDestination == SettingsDestination.ByeDpi) {
        AppSettingsByeDpi(modifier)
    } else if (settingsDestination == SettingsDestination.Warp) {
        AppSettingsWarp(modifier)
    } else if (settingsDestination == SettingsDestination.AutoMode) {
        AppSettingsAutoMode(modifier)
    } else if (settingsDestination == SettingsDestination.Opera) {
        AppSettingsOpera(modifier)
    } else if (settingsDestination == SettingsDestination.Masque) {
        AppSettingsMasque(modifier)
    } else if (settingsDestination == SettingsDestination.GfVpn) {
        AppSettingsGfVpn(modifier)
    } else if (settingsDestination == SettingsDestination.MasterDns) {
        AppSettingsMasterDns(modifier)
    } else if (settingsDestination == SettingsDestination.Logs) {
        AppSettingsLogs(modifier)
    } else if (settingsDestination == SettingsDestination.TrafficStats) {
        AppSettingsTrafficStats(modifier)
    } else if (settingsDestination == SettingsDestination.About) {
        DesktopAboutScreen(modifier = modifier)
    } else if (settingsDestination == SettingsDestination.Urnetwork) {
        AppSettingsUrnetwork(modifier)
    } else if (settingsDestination == SettingsDestination.Backup) {
        DesktopBackupScreen(
            modifier = modifier,
            message = desktopBackupMessage,
            busy = desktopBackupBusy,
            onExport = exportDesktopBackup,
            onImport = importDesktopBackup,
        )
    } else if (settingsDestination == SettingsDestination.Language) {
        DesktopLanguageScreen(
            modifier = modifier,
            currentTag = userPreferences.languageTag,
            saveError = profileSaveError,
            onSelect = { tag ->
                savePreferenceChange(userPreferences.copy(languageTag = tag), "Не удалось сохранить язык интерфейса.")
            },
        )
    } else {
        SettingsDestinationPage(
            destination = requireNotNull(settingsDestination),
            modifier = modifier,
        )
    }
}

@Composable
private fun DesktopAppState.AppSettingsOverview(modifier: Modifier) {
    SettingsPage(
        scrollState = settingsScrollState,
        modifier = modifier,
        appearance = DesktopSettingsAppearance(
            languageTag = userPreferences.languageTag,
        ),
        manualEngineId = userPreferences.manualEngineId,
        onManualEngineSelect = { selectManualEngine(it) },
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
                    savePreferenceChange(
                        userPreferences.copy(ipv6Enabled = enabled),
                        "Не удалось сохранить настройку IPv6.",
                    )
                },
            ),
        ),
        preferencesError = profileSaveError,
        onOpenServers = { navigationState.openTab(DesktopTab.Servers) },
        onOpenSplitTunnel = { navigationState.openTab(DesktopTab.SplitTunnel) },
        onNavigate = navigationState::openSettingsDestination,
    )
}

@Composable
private fun DesktopAppState.AppSettingsSingbox(modifier: Modifier) {
    SingboxProfileSettingsScreen(
        modifier = modifier,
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
                savePreferenceChange(
                    userPreferences.copy(singboxChainProfileIds = ids),
                    "Не удалось сохранить цепочку sing-box.",
                )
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
}

@Composable
private fun DesktopAppState.AppSettingsFptn(modifier: Modifier) {
    FptnDesktopSettingsScreen(
        modifier = modifier,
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
        onImport = importFptnToken,
        tokenActions = FptnTokenActions(
            importError = fptnImportError,
            save = { saveFptnTokenText(it) },
            clearError = { fptnImportError = null },
            connectionError = fptnConnectionError,
        ),
        onSelectServer = selectFptnServer,
        onConnect = connectFptn,
        onDisconnect = {
            cancelHomeSwitch()
            disconnectFptn()
        },
    )
}

@Composable
private fun DesktopAppState.AppSettingsByeDpi(modifier: Modifier) {
    val policyByeDpiSession = proxyConnectionSnapshot.engineId == "byedpi-singbox"
    val byeDpiScreenState =
        if (policyByeDpiSession) proxyConnectionSnapshot.state else byeDpiState
    ByeDpiDesktopSettingsScreen(
        modifier = modifier,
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
        onDisconnect = {
            cancelHomeSwitch()
            disconnectByeDpi()
        },
    )
}

@Composable
private fun DesktopAppState.AppSettingsWarp(modifier: Modifier) {
    WarpProfileSettingsScreen(
        onBack = navigationState::back,
        runtimeSupport = warpRuntimeSupport,
        modifier = modifier,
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
                        warpProfileError = engineStartError(
                            result,
                            failure,
                            fallback = "Не удалось подключить WARP.",
                            exceptionFallback = "Не удалось безопасно подключить WARP.",
                            rejected = "Другое переключение уже выполняется.",
                        )
                    }
                }
            },
            onDisconnect = {
                cancelHomeSwitch()
                cancelDesktopIpMetadataLookup()
                if (policyRuntime.disconnectIfOwnedBy("warp") == null) warpConnection.disconnect()
            },
            onCreateCopy = createWarpProfileCopy,
            onSelect = saveWarpProfileSelection,
            onRename = renameWarpProfile,
            onEdit = editWarpProfile,
            onDelete = deleteWarpProfile,
        ),
    )
}

@Composable
private fun DesktopAppState.AppSettingsAutoMode(modifier: Modifier) {
    DesktopAutoModeSettingsScreen(
        modifier = modifier,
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
        saveError = profileSaveError,
        proxyChainEnabled = userPreferences.desktopProxyChainEnabled,
        onProxyChainEnabledChange = { enabled ->
            val updated = userPreferences.copy(desktopProxyChainEnabled = enabled)
            savePreferenceChange(updated, "Не удалось сохранить настройку цепочки.")
        },
        onMove = { engineId, delta ->
            val current = userPreferences.engineAutoPriority
            val index = current.indexOf(engineId)
            val target = index + delta
            if (index >= 0 && target in current.indices) {
                val reordered = current.toMutableList().apply {
                    add(target, removeAt(index))
                }
                val updated = userPreferences.copy(engineAutoPriority = reordered)
                savePreferenceChange(updated, "Не удалось сохранить порядок Auto-режима.")
            }
        },
    )
}

@Composable
private fun DesktopAppState.AppSettingsOpera(modifier: Modifier) {
    DesktopOperaSettingsScreen(
        modifier = modifier,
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
            val updated = userPreferences.copy(engineAutoPriority = priority)
            savePreferenceChange(updated, "Не удалось сохранить Auto-приоритет Opera.")
        },
        onSave = { region, selection, address ->
            val updatedPreferences = userPreferences.copy(
                operaRegion = region,
                operaSelection = selection,
                operaServerAddress = address,
            )
            savePreferenceChange(updatedPreferences, "Не удалось сохранить настройки Opera Proxy.")
        },
    )
}

@Composable
private fun DesktopAppState.AppSettingsMasque(modifier: Modifier) {
    DesktopMasqueSettingsScreen(
        modifier = modifier,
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
}

@Composable
private fun DesktopAppState.AppSettingsGfVpn(modifier: Modifier) {
    DesktopGfVpnSettingsScreen(
        modifier = modifier,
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
            onDisconnect = {
                cancelHomeSwitch()
                disconnectMasterDns()
            },
        ),
    )
}

@Composable
private fun DesktopAppState.AppSettingsMasterDns(modifier: Modifier) {
    DesktopMasterDnsSettingsScreen(
        modifier = modifier,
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
        onDisconnect = {
            cancelHomeSwitch()
            disconnectMasterDns()
        },
    )
}

@Composable
private fun DesktopAppState.AppSettingsLogs(modifier: Modifier) {
    DesktopLogsScreen(
        modifier = modifier,
        entries = desktopLogEntries,
        error = desktopLogError,
        actionMessage = desktopLogActionMessage,
        logLocation = desktopLogStore.location().toString(),
        onRefresh = refreshDesktopLogs,
        onClear = clearDesktopLogs,
        onCopy = { text ->
            runCatching { ui.copyText(text) }.onSuccess {
                desktopLogActionMessage = "Журнал скопирован в буфер обмена."
            }.onFailure {
                desktopLogActionMessage = "Не удалось скопировать журнал."
            }
        },
        onExport = export@{ text ->
            runCatching {
                val target = ui.chooseLogExportFile() ?: return@export
                DesktopLogExport.write(target.toPath(), text)
            }.onSuccess {
                desktopLogActionMessage = "Файл журнала сохранён."
            }.onFailure {
                desktopLogActionMessage = "Не удалось сохранить файл журнала."
            }
        },
    )
}

@Composable
private fun DesktopAppState.AppSettingsTrafficStats(modifier: Modifier) {
    DesktopTrafficStatsScreen(
        modifier = modifier,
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
}

@Composable
private fun DesktopAppState.AppSettingsUrnetwork(modifier: Modifier) {
    UrnetworkDesktopSettingsScreen(
        modifier = modifier,
        termsAccepted = userPreferences.urNetworkTermsAccepted,
        connection = urNetworkSnapshot,
        runtimeSupported = UrnetworkDesktopHostAdapter.isSupportedPlatform(),
        onAcceptTerms = ::acceptUrnetworkTerms,
    )
}

@Composable
private fun DesktopAppState.AppSplitTunnel(modifier: Modifier) {
    DesktopRoutingScreen(
        modifier = modifier,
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
            runCatching { ui.copyText(json) }.fold(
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
}

@Composable
private fun DesktopAppState.HandoverPromptDialog() {
    handoverPrompt?.let { prompt ->
        // A second click can be queued before Compose disables the buttons.
        fun canRespond() = handoverPrompt == prompt && !handoverRetryInProgress
        fun dismiss() {
            if (canRespond()) handoverPrompt = null
        }
        AlertDialog(
            onDismissRequest = ::dismiss,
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
                        if (!canRespond()) return@Button
                        handoverRetryInProgress = true
                        handoverRetryError = null
                        startDesktopEngineAttempt(prompt.engineId, true).whenComplete { result, failure ->
                            SwingUtilities.invokeLater {
                                if (handoverPrompt != prompt) return@invokeLater
                                handoverRetryInProgress = false
                                if (result == DesktopEngineStartOutcome.Started) handoverPrompt = null
                                handoverRetryError = engineStartError(
                                    result,
                                    failure,
                                    fallback = "Не удалось запустить выбранный движок.",
                                    exceptionFallback = "Не удалось повторить подключение.",
                                    cancelled = "Подключение отменено.",
                                )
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
                    onClick = ::dismiss,
                ) { Text("Оставить как есть") }
            },
        )
    }
}
