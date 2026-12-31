package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ru.ozero.app.ui.settings.engines.SharedTrafficLabels
import ru.ozero.app.ui.settings.engines.SharedTrafficState
import ru.ozero.app.ui.settings.engines.SharedTrafficDay
import ru.ozero.app.ui.settings.engines.UrnetworkSharedTrafficRenderer
import ru.ozero.desktop.settings.UrnetworkDesktopTrafficHistory
import ru.ozero.desktop.settings.desktopString
import ru.ozero.app.ui.utils.formatBytes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DesktopAboutScreen
import ru.ozero.desktop.settings.DesktopAutoModeSettingsScreen
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopGfVpnActions
import ru.ozero.desktop.settings.DesktopGfVpnCatalogState
import ru.ozero.desktop.settings.DesktopGfVpnScreenFeedback
import ru.ozero.desktop.settings.DesktopGfVpnSettingsScreen
import ru.ozero.desktop.settings.DesktopLanguageScreen
import ru.ozero.desktop.settings.DesktopServers
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopLogExport
import ru.ozero.app.ui.settings.engines.MasqueProfileState
import ru.ozero.app.ui.settings.engines.WarpProfileState
import ru.ozero.desktop.settings.desktopMasqueProfile
import ru.ozero.desktop.settings.DesktopOperaSettingsScreen
import ru.ozero.desktop.settings.DesktopRoutingScreen
import ru.ozero.desktop.settings.DesktopRoutingValueChecker
import ru.ozero.desktop.settings.DesktopRunningProcesses
import ru.ozero.desktop.settings.DesktopTrafficStatsScreen
import ru.ozero.desktop.settings.FptnAdvancedSettings
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.settings.FptnDesktopSettingsScreen
import ru.ozero.desktop.settings.FptnSniEditorUiActions
import ru.ozero.desktop.settings.FptnSniEditorUiState
import ru.ozero.desktop.settings.FptnTokenActions
import ru.ozero.desktop.settings.SingboxDnsSelection
import ru.ozero.desktop.settings.SingboxImportInputs
import ru.ozero.desktop.settings.SingboxNavigationActions
import ru.ozero.desktop.settings.SingboxProfileSettingsScreen
import ru.ozero.desktop.settings.SingboxSubscriptionSelection
import ru.ozero.desktop.settings.SingboxSubscriptionState
import ru.ozero.desktop.settings.UrnetworkDesktopLocationQuery
import ru.ozero.desktop.settings.UrnetworkDesktopSettingsScreen
import ru.ozero.desktop.settings.WarpProfileActions
import ru.ozero.desktop.settings.desktopWarpProfile
import ru.ozero.desktop.settings.desktopMoveAutoChoice
import ru.ozero.desktop.vpn.core.DesktopVpnController

@Composable
internal fun DesktopAppState.AppSettings(
    modifier: Modifier,
    singboxAdvanced: Boolean = false,
    gfVpnAdvanced: Boolean = false,
    onSingboxAdvancedBack: () -> Unit = {},
    onSingboxBack: () -> Unit = {},
    onSingboxAdvancedOpen: () -> Unit = {},
    onGfVpnAdvancedChanged: (Boolean) -> Unit = {},
) {
    when (settingsDestination) {
        null -> AppSettingsOverview(modifier)
        SettingsDestination.Servers -> DesktopServers(onBack = navigationState::back, modifier = modifier)
        SettingsDestination.Singbox ->
            AppSettingsSingbox(modifier, singboxAdvanced, onSingboxAdvancedBack, onSingboxBack, onSingboxAdvancedOpen)
        SettingsDestination.Dns -> DesktopDnsSettingsScreen(
            modifier = modifier,
            settings = desktopDnsSettings,
            preferencesError = dnsSaveError,
        )
        SettingsDestination.Fptn -> AppSettingsFptn(modifier)
        SettingsDestination.ByeDpi -> AppSettingsByeDpi(modifier)
        SettingsDestination.Warp, SettingsDestination.Masque -> AppSettingsWarpTransports(modifier)
        SettingsDestination.AutoMode -> AppSettingsAutoMode(modifier)
        SettingsDestination.Opera -> AppSettingsOpera(modifier)
        SettingsDestination.GfVpn -> AppSettingsGfVpn(modifier, gfVpnAdvanced, onGfVpnAdvancedChanged)
        SettingsDestination.Urnetwork -> AppSettingsUrnetwork(modifier)
        else -> AppGeneralSettings(modifier)
    }
}

@Composable
private fun DesktopAppState.AppGeneralSettings(modifier: Modifier) {
    when (settingsDestination) {
        SettingsDestination.Logs -> AppSettingsLogs(modifier)
        SettingsDestination.TrafficStats -> AppSettingsTrafficStats(modifier)
        SettingsDestination.About -> DesktopAboutScreen(onBack = navigationState::back, modifier = modifier)
        SettingsDestination.Backup -> DesktopBackupScreen(
            onBack = navigationState::back,
            modifier = modifier,
            message = desktopBackupMessage,
            busy = desktopBackupBusy,
            onExport = exportDesktopBackup,
            onImport = this::previewDesktopBackup,
            onMessageDismissed = { if (desktopBackupMessage == it) desktopBackupMessage = null },
        )
        SettingsDestination.Language -> DesktopLanguageScreen(
            modifier = modifier,
            onBack = navigationState::back,
            currentTag = userPreferences.languageTag,
            saveError = profileSaveError,
            onSelect = { tag ->
                saveLocalizedPreferenceChange(userPreferences.copy(languageTag = tag), "desktop_pref_language")
            },
        )
        else -> SettingsDestinationPage(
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
        autoStartUnavailableReason = autoStartManager.availabilityError()?.let {
            desktopString(loginMessageKey(it, "desktop_login_enable"))
        },
        autoStartError = autoStartError,
        onAutoStartToggle = this::updateAutoStartPreference,
        networkSettings = DesktopNetworkSettings(
            gfVpnSupported = gfVpnController.supported,
            dnsPresetId = userPreferences.dnsPresetId,
            ipv6 = DesktopIpv6Settings(
                enabled = userPreferences.ipv6Enabled,
                available = desktopIpv6Available(userPreferences.manualEngineId),
                onToggle = { saveIpv6Preference(it) },
                saveError = ipv6SaveError,
                editable = !settingsChangeBlocked,
            ),
        ),
        preferencesError = profileSaveError,
        onBack = navigationState::back,
        onOpenSplitTunnel = { navigationState.openSettingsTab(DesktopTab.SplitTunnel) },
        onNavigate = navigationState::openSettingsDestination,
    )
}

@Composable
private fun DesktopAppState.AppSettingsSingbox(
    modifier: Modifier, advanced: Boolean, onAdvancedBack: () -> Unit, onBack: () -> Unit, onAdvancedOpen: () -> Unit,
) {
    var savedPreview by remember { mutableStateOf<SingboxDesktopProfile?>(null) }
    var previewReadError by remember { mutableStateOf(false) }
    val hasSubscriptionSelection = hasSelectedSingboxSubscription
    LaunchedEffect(
        profile, userPreferences.singboxSelectionId, hasSubscriptionSelection,
    ) {
        previewReadError = false
        savedPreview = if (
            profile == null &&
            userPreferences.singboxSelectionId == null &&
            !hasSubscriptionSelection
        ) {
            runCatching { singboxProfileStore.load()?.takeIf { canPreviewSavedSingbox(it) } }
                .onFailure { previewReadError = true }
                .getOrNull()
        } else {
            null
        }
    }
    val autoPlan = if (singboxAutomaticSelected) singboxAutomaticPlan else null
    val importErrorKey = manualImportErrorKey
    val manualImportError = if (importErrorKey == null) null else desktopString(importErrorKey)
    SingboxProfileSettingsScreen(
        modifier = modifier,
        advanced = advanced,
        navigation = SingboxNavigationActions(
            onAdvancedBack = onAdvancedBack,
            onBack = onBack,
            onOpenAdvanced = onAdvancedOpen,
        ),
        dns = SingboxDnsSelection(
            userPreferences.dnsPresetId, desktopDnsSettings(profileSaveErrorMessage).onPresetSelected,
        ),
        scrollState = singboxSettingsScrollState,
        importInputs = singboxImportInputs(savedPreview, previewReadError, hasSubscriptionSelection),
        connectionSnapshot = connectionSnapshot,
        subscriptionState = singboxSubscriptionState(manualImportError),
        subscriptionActions = singboxSubscriptionActions().copy(
            onCancelManualImport = ::cancelDesktopManualGroupImport,
        ),
        selection = singboxSubscriptionSelection(autoPlan?.isFailure == true),
        onSelectImportedProfile = ::selectImportedSingboxProfile,
        onImport = importSingboxProfile,
        onSaveSelection = {
            val preview = savedPreview
            if (profile == null && preview != null) saveSavedSingboxPreview(preview) else saveSingboxProfileSelection()
        },
        isCurrentImportedProfile = { candidate -> isCurrentSingboxPreview(candidate, savedPreview) },
    )
}

@Composable
private fun DesktopAppState.singboxImportInputs(
    savedPreview: SingboxDesktopProfile?, previewReadError: Boolean, hasSubscriptionSelection: Boolean,
): SingboxImportInputs {
    return SingboxImportInputs(
        profile = profile ?: savedPreview,
        profileId = profileId ?: savedPreview?.desktopSelectionId(),
        savedProfileId = savedProfileId?.takeUnless {
            userPreferences.isLocalSingboxSelection() &&
                profile != null &&
                profile?.sourceJson != persistedLocalSingboxProfile?.sourceJson
        },
        importError = singboxImportError ?: if (previewReadError) {
            desktopString("desktop_action_saved_preview_read_failed")
        } else {
            null
        },
        preferencesError = profileSaveError,
        preferencesErrorEvent = profileSaveErrorMessage.eventSequence,
        manualFileImport = singboxManualFileImport,
        onManualDialogChange = ::onSingboxManualDialogChanged,
        discardManualFileImport = {
            singboxManualFileImportErrorKey?.let { subscriptionErrorMessage.setResource(it) }
            singboxManualFileImport = null
            singboxManualFileImportErrorKey = null
        },
        clearManualFileImport = {
            manualImportErrorKey = singboxManualFileImportErrorKey
            singboxManualFileImport = null
            singboxManualFileImportErrorKey = null
        },
        manualImportSuccess = singboxManualImportSuccess,
        clearManualImportSuccess = { singboxManualImportSuccess = null },
        hasLocalProfile = savedPreview != null ||
            (profile != null && (!hasSubscriptionSelection || profile === importedSingboxProfile?.get())),
    )
}

internal fun DesktopAppState.singboxSubscriptionState(manualImportError: String?) = SingboxSubscriptionState(
    manualImportInProgress = singboxManualImportInProgress || singboxGroupFileImportInProgress,
    subscriptions = subscriptionGroups,
    subscriptionStoreAvailable = subscriptionStoreAvailable,
    refreshingSubscriptionId = refreshingSubscriptionId,
    subscriptionError = subscriptionError,
    addSubscriptionError = addSubscriptionError,
    backgroundRefreshError = backgroundRefreshError.value,
    manualImportError = manualImportError,
    anotherSessionActive = cachedSingboxSelectionBlocked(includeLive = false),
    profileChoicesBlocked = singboxChoicesBlocked(includeLive = false),
    tunStatusKey = singboxTunStatusKey(
        proxyConnectionSnapshot.engineId,
        desktopHomeAccess(
            proxyConnectionSnapshot,
            byeDpiState,
            policyProbe != null,
            policyRuntime.currentPolicySession?.probeResult,
            connecting = autoConnectPending,
        ),
    ),
    probe = ru.ozero.desktop.settings.SingboxProbePresentation(
        results = singboxProbeResults.takeIf { singboxProbeIpv6 == userPreferences.ipv6Enabled }.orEmpty(),
        pending = singboxProbePendingIds,
        total = singboxProbeTotal,
        running = singboxProbeRunning,
        cleanupPending = singboxProbeCleanupPending,
        error = singboxProbeError,
        timeoutSeconds = userPreferences.singboxProbeTimeoutSeconds,
    ),
)

private fun DesktopAppState.singboxSubscriptionSelection(automaticUnavailable: Boolean) =
    SingboxSubscriptionSelection(
        byeDpiChainEnabled = userPreferences.desktopProxyChainEnabled,
        byeDpiChainAvailable = byeDpiCapabilities.availableForFullTunnel,
        onByeDpiChainChange = { enabled ->
            val idle = !cachedSingboxSelectionBlocked(includeLive = true) && !desktopProbeBlocksConnection
            if (idle && (!enabled || byeDpiCapabilities.availableForFullTunnel)) {
                saveLocalizedPreferenceChange(
                    userPreferences.copy(desktopProxyChainEnabled = enabled),
                    "desktop_onboarding_save_failed",
                )
            }
        },
        selectedSubscriptionProfileId = selectedSubscriptionProfileId,
        chainProfileIds = userPreferences.singboxChainProfileIds,
        onChainProfileToggle = { id, enabled -> changeSingboxChainMember(id, enabled) },
        onMoveChainProfile = ::moveSingboxChainMember,
        onRemoveMissingChainProfile = { id, snapshot ->
            changeSingboxChainMember(id, add = false, missingSnapshot = snapshot)
        },
        sortSubscriptionProfilesByName = userPreferences.singboxSortByName,
        onSubscriptionProfileSortChanged = setSubscriptionProfileSortByName,
        onSelectSubscriptionProfile = { selectSubscriptionProfile(it) },
        autoGroupId = userPreferences.singboxAutoGroupId,
        excludedCountriesByGroup = userPreferences.singboxExcludedCountriesByGroup,
        pinnedProfileId = userPreferences.singboxPinnedProfileId,
        onSelectAutoGroup = { selectAutomaticSingbox(it) },
        onSetExcludedCountries = { id, countries, done -> done(setSingboxExcludedCountries(id, countries)) },
        onPinProfile = ::pinSingboxProfile,
        onUnpinMissingProfile = ::unpinSingboxProfile,
        automaticSelected = singboxAutomaticSelected,
        automaticUnavailable = automaticUnavailable,
        onSelectAutomatic = { selectAutomaticSingbox() },
    )

@Composable
private fun DesktopAppState.AppSettingsFptn(modifier: Modifier) {
    val shared = proxyConnectionSnapshot.sharedPolicyOwns("fptn")
    FptnDesktopSettingsScreen(
        modifier = modifier,
        scrollState = fptnSettingsScrollState,
        servers = fptnToken?.servers.orEmpty(),
        savedToken = fptnRawToken.orEmpty(),
        advanced = FptnAdvancedSettings(
            bypassMethod = userPreferences.fptnBypassMethod,
            preferences = userPreferences,
            onExperimentalSave = { network, ip, attempts, pause, reset ->
                updateFptnExperimentalSettings(network, ip, attempts, pause, reset)
            },
            onBypassMethodChange = { updateFptnBypassMethod(it) },
        ),
        onBack = navigationState::back,
        selectedServer = selectedFptnServer,
        sniEditorState = FptnSniEditorUiState(fptnSni, fptnSniDraft, fptnSniError),
        sniEditorActions = FptnSniEditorUiActions(
            onChange = updateFptnSniDraft,
            onSave = saveFptnSni,
            onReset = resetFptnSni,
        ),
        state = if (shared) proxyConnectionSnapshot.state else fptnSnapshot.state,
        operationPending = fptnSnapshot.operationPending,
        failure = (
            fptnServerPreferenceError ?: proxyConnectionSnapshot.errorMessage.takeIf { shared }
                ?: fptnSnapshot.errorMessage
            )?.let {
            DesktopUiText.render(it, DesktopStrings.resolveTag(userPreferences.languageTag))
        },
        tokenActions = FptnTokenActions(
            importError = fptnImportError,
            save = { saveFptnTokenText(it) },
            clearError = { fptnImportError = null },
            connectionError = fptnConnectionError,
            sharedPolicy = shared,
            autoSelect = FptnDesktopServerSelection.pinnedId(
                userPreferences.fptnServerId, fptnToken?.servers.orEmpty(),
            ) == null,
            selectAuto = { selectAutomaticFptnServer() },
        ),
        onSelectServer = selectFptnServer,
    )
}

@Composable
private fun DesktopAppState.AppSettingsByeDpi(modifier: Modifier) {
    var strategyOpen by remember { mutableStateOf(false) }
    if (strategyOpen) {
        LaunchedEffect(Unit) { loadByeDpiStrategyHistory() }
        DesktopByeDpiStrategyScreen(
            modifier, byeDpiStrategyState,
            options = byeDpiStrategyOptions,
            canStart = !settingsChangeBlocked && byeDpiCapabilities.availableForFullTunnel,
            canApply = !settingsChangeBlocked,
            onBack = { strategyOpen = false },
            onStart = ::startByeDpiStrategyProbe,
            onStop = ::stopByeDpiStrategyProbe,
            onApply = ::applyByeDpiStrategyResult,
            saved = DesktopSavedByeDpiPanel(
                entries = byeDpiSettings.savedStrategies,
                activeArgs = runCatching { byeDpiSettings.effectiveArgs() }.getOrNull().orEmpty(),
                edit = ::editByeDpiSavedStrategy,
                pin = ::pinByeDpiSavedStrategy,
                delete = ::deleteByeDpiSavedStrategy,
                apply = ::applyByeDpiSavedStrategy,
            ),
        )
        return
    }
    val policyByeDpiSession = DesktopEngineSessionVerifier.isPolicyByeDpiEngine(proxyConnectionSnapshot.engineId)
    val shared = !policyByeDpiSession &&
        (
            proxyConnectionSnapshot.sharedPolicyOwns("byedpi") ||
                proxyConnectionSnapshot.sharedPolicyOwns("byedpi-singbox")
            )
    val byeDpiScreenState =
        if (policyByeDpiSession || shared) proxyConnectionSnapshot.state else byeDpiState
    ByeDpiDesktopSettingsScreen(
        modifier = modifier,
        onBack = navigationState::back,
        availability = ByeDpiScreenAvailability(
            byeDpiCapabilities.availableForFullTunnel,
            DesktopUiText.render(byeDpiCapabilities.reason, DesktopStrings.resolveTag(userPreferences.languageTag)),
        ),
        state = byeDpiScreenState,
        failure = (
            if (byeDpiStrategyBlocksConnection) {
                desktopProbeBusyMessage
            } else if (policyByeDpiSession || shared) {
                proxyConnectionSnapshot.errorMessage
            } else {
                byeDpiFailure
            }
            )?.let { DesktopUiText.render(it, DesktopStrings.resolveTag(userPreferences.languageTag)) },
        operationPending =
        byeDpiOperationPending || proxyConnectionSnapshot.operationPending || byeDpiStrategyBlocksConnection,
        settings = byeDpiSettings,
        settingsError = byeDpiSettingsError,
        presentation = ByeDpiConnectionPresentation(
            sharedPolicy = shared,
            unconfirmed = desktopHomeAccess(
                proxyConnectionSnapshot, byeDpiState, policyProbe != null,
                policyRuntime.currentPolicySession?.probeResult, connecting = autoConnectPending,
            ) == DesktopHomeAccess.Unconfirmed,
        ),
        onOpenStrategy = if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            { strategyOpen = true }
        } else {
            null
        },
        settingsEditable = byeDpiSettingsEditable(byeDpiScreenState, shared),
        onSaveSettings = ::saveByeDpiScreenSettings,
        onConnect = connectByeDpi,
        onDisconnect = {
            cancelHomeSwitch()
            disconnectByeDpi()
        },
    )
}

private fun DesktopAppState.byeDpiSettingsEditable(state: DesktopVpnController.State, shared: Boolean): Boolean =
    state == DesktopVpnController.State.STOPPED &&
        !shared &&
        !byeDpiOperationPending &&
        !proxyConnectionSnapshot.operationPending &&
        !byeDpiStrategyBlocksConnection

private fun DesktopAppState.saveByeDpiScreenSettings(candidate: DesktopByeDpiSettings) {
    runCatching { byeDpiSettingsStore.save(candidate) }
        .onSuccess {
            byeDpiSettings = candidate
            byeDpiSettingsError = null
        }
        .onFailure { byeDpiSettingsErrorMessage.setResource("desktop_pref_byedpi_save") }
}

@Composable
internal fun DesktopAppState.AppSettingsWarp(modifier: Modifier): WarpProfileState {
    val shared = proxyConnectionSnapshot.sharedPolicyOwns("warp")
    val snapshot = if (shared) {
        warpConnectionSnapshot.copy(
            errorMessage = proxyConnectionSnapshot.errorMessage ?: warpConnectionSnapshot.errorMessage,
        )
    } else {
        warpConnectionSnapshot
    }
    return desktopWarpProfile(
        onBack = navigationState::back,
        modifier = modifier,
        scrollState = warpSettingsScrollState,
        profiles = warpProfiles,
        selectedProfileId = selectedWarpProfileId,
        importError = warpProfileError,
        importSuccessCount = warpImportSuccessCount,
        connectionSnapshot = snapshot.copy(
            errorMessage = snapshot.errorMessage?.let {
                DesktopUiText.render(it, DesktopStrings.resolveTag(userPreferences.languageTag))
            },
        ),
        registrationInProgress = warpRegistrationInProgress,
        registrationProgress = warpRegistrationProgress,
        registrationCurrent = warpRegistrationCurrent,
        registrationTotal = warpRegistrationTotal,
        cooldownRemainingMs = warpCooldownRemainingMs,
        actions = WarpProfileActions(
            onGenerate = generateWarpProfile,
            onCancelGenerate = cancelWarpProfileGeneration,
            onImport = importWarpProfile,
            onSelect = selectManualWarpProfile,
            onEdit = editWarpProfile,
            onDelete = deleteWarpProfile,
            sharedPolicy = shared,
        ),
    )
}

@Composable
private fun DesktopAppState.AppSettingsAutoMode(modifier: Modifier) {
    DesktopAutoModeSettingsScreen(
        onBack = navigationState::back,
        modifier = modifier,
        priority = userPreferences.engineAutoPriority,
        manualEngineId = userPreferences.manualEngineId,
        saveError = profileSaveError,
        onMove = { engineId, delta ->
            val current = userPreferences.engineAutoPriority
            val reordered = desktopMoveAutoChoice(current, engineId, delta)
            if (reordered != current) {
                val updated = userPreferences.copy(engineAutoPriority = reordered)
                saveLocalizedPreferenceChange(updated, "desktop_pref_auto_order")
            }
        },
    )
}

@Composable
private fun DesktopAppState.AppSettingsOpera(modifier: Modifier) {
    DesktopOperaSettingsScreen(
        modifier = modifier,
        onBack = navigationState::back,
        scrollState = operaSettingsScrollState,
        region = userPreferences.operaRegion,
        selection = userPreferences.operaSelection,
        serverAddress = userPreferences.operaServerAddress,
        serverList = operaServerList,
        autoEnabled = DesktopEngineOption.OPERA.name in userPreferences.engineAutoPriority,
        saveError = operaSaveErrorMessage.value ?: operaAutoSaveErrorMessage.value,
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
            saveLocalizedPreferenceChange(updated, "desktop_pref_opera_auto", operaAutoSaveErrorMessage)
        },
        onSave = { region, selection, address -> saveOperaSettings(region, selection, address) },
        onSelectAddress = { region, address -> selectOperaServerAddress(region, address) },
    )
}

@Composable
internal fun DesktopAppState.AppSettingsMasque(modifier: Modifier): MasqueProfileState {
    return desktopMasqueProfile(
        modifier = modifier,
        onBack = navigationState::back,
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
internal fun DesktopAppState.AppSettingsGfVpn(
    modifier: Modifier,
    advanced: Boolean = false,
    onAdvancedChanged: (Boolean) -> Unit = {},
) {
    DesktopGfVpnSettingsScreen(
        modifier = modifier,
        scrollState = gfVpnSettingsScrollState,
        showTitle = false,
        advanced = advanced,
        onAdvancedChanged = onAdvancedChanged,
        settings = gfVpnSettings,
        nodes = gfVpnNodes,
        latencies = gfVpnLatencies,
        autoEnabled = DesktopEngineOption.GFVPN.name in userPreferences.engineAutoPriority,
        feedback = DesktopGfVpnScreenFeedback(
            message = when {
                gfVpnSharedPolicyOwned -> desktopString("desktop_gfvpn_shared_policy")
                gfVpnAutoRefreshPending -> desktopString("desktop_gfvpn_refreshing_background")
                else -> gfVpnMessage
            },
            error = gfVpnError ?: proxyConnectionSnapshot.errorMessage
                .takeIf { gfVpnSessionActive || gfVpnSharedPolicyOwned }
                ?.let { desktopString(gfVpnStartResource(it)) }
                ?: gfVpnAutoRefreshError,
            busy = gfVpnBusy || desktopBackupRestoring,
            operationPending = gfVpnOperationPending || gfVpnSharedPolicyOwned,
            canCancelStart = gfVpnStartOwner != null && !gfVpnStartCancelling,
        ),
        runtimeSupported = gfVpnController.supported,
        cyberportalCatalog = DesktopGfVpnCatalogState(gfVpnPublicPacks, gfVpnPublicPacksLoading),
        state = gfVpnConnectionState,
        actions = DesktopGfVpnActions(
            onSave = saveGfVpnSettings,
            onRefresh = refreshGfVpn.takeUnless { gfVpnAutoRefreshPending },
            onMeasure = measureGfVpn,
            onSelect = selectGfVpnNode,
            onAutoEnabled = setGfVpnAutoEnabled,
            onLoadCyberportalPacks = loadGfVpnCyberportalPacks,
            onOpenSplitTunnel = { navigationState.openSettingsTab(DesktopTab.SplitTunnel) },

        ),
    )
}

@Composable
private fun DesktopAppState.AppSettingsLogs(modifier: Modifier) {
    DesktopLogsScreen(
        onBack = navigationState::back,
        modifier = modifier,
        entries = desktopLogEntries,
        error = desktopLogError,
        actionMessage = desktopLogActionMessage,
        logLocation = desktopLogStore.location().toString(),
        onRefresh = refreshDesktopLogs,
        onClear = clearDesktopLogs,
        onCopy = { text ->
            runCatching { ui.copyText(text) }.onSuccess {
                logActionMessage.setResource("desktop_logs_copied")
            }.onFailure {
                logActionMessage.setResource("desktop_logs_copy_failed")
            }
        },
        onExport = export@{ text ->
            runCatching {
                val target = ui.chooseLogExportFile(userPreferences.languageTag) ?: return@export
                DesktopLogExport.write(target.toPath(), text)
            }.onSuccess {
                logActionMessage.setResource("desktop_logs_exported")
            }.onFailure {
                logActionMessage.setResource("desktop_logs_export_failed")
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
        onBack = navigationState::back,
        error = desktopTrafficStatsError,
        onDeleteSession = deleteDesktopTrafficSession,
        onClearSessions = clearDesktopTrafficSessions,
    )
}

@Composable
private fun DesktopAppState.AppSettingsUrnetwork(modifier: Modifier) {
    var query by remember { mutableStateOf("") }
    var showTraffic by remember { mutableStateOf(false) }
    val history = remember { UrnetworkDesktopTrafficHistory() }
    val dailyBytesState = remember { mutableStateOf<List<SharedTrafficDay>>(emptyList()) }
    val recordedState = remember { mutableStateOf<Pair<java.time.LocalDate, Long>?>(null) }
    val servicesState = remember { mutableStateOf<UrnetworkDesktopServices?>(null) }
    val dailyBytes by dailyBytesState
    val services by servicesState
    val connected = urNetworkSnapshot.state in setOf(
        UrnetworkDesktopConnection.State.CONNECTED, UrnetworkDesktopConnection.State.VERIFIED,
    )
    UrnetworkServicesEffect(connected, query, history, servicesState, dailyBytesState, recordedState)
    LaunchedEffect(showTraffic) {
        if (showTraffic) loadUrnetworkTrafficHistory(history, dailyBytesState, recordedState)
    }
    if (showTraffic) {
        val peakFormat = desktopString("urnetwork_shared_traffic_chart_peak", "%s")
        UrnetworkSharedTrafficRenderer(
            modifier = modifier,
            state = SharedTrafficState(
                unpaidBytes = services?.sharedTraffic?.unpaidBytes ?: 0L,
                isLoading = connected && services?.sharedTraffic == null,
                dailyBytes = dailyBytes,
            ),
            labels = SharedTrafficLabels(
                title = desktopString("urnetwork_shared_traffic_title"),
                back = desktopString("settings_back"),
                chartTitle = desktopString("urnetwork_shared_traffic_chart_title"),
                chartEmpty = desktopString("urnetwork_shared_traffic_chart_empty"),
                provided = desktopString("urnetwork_shared_traffic_provided"),
                formatBytes = ::formatBytes,
                peak = { peakFormat.replace("%s", it) },
            ),
            onBack = { showTraffic = false },
        )
        return
    }
    UrnetworkDesktopSettingsScreen(
        modifier = modifier,
        onBack = navigationState::back,
        onOpenSharedTraffic = { showTraffic = true },
        connection = urNetworkSnapshot,
        runtimeSupported = UrnetworkDesktopHostAdapter.isSupportedPlatform(),
        performance = userPreferences.urNetworkPerformance,
        provideNetwork = userPreferences.urNetworkProvideNetwork,
        onProvideNetworkChange = ::saveUrnetworkProvideNetwork,
        performanceEditable = !urNetworkSettingsBlocked(),
        services = services,
        selectedLocation = userPreferences.urNetworkLocation,
        locationQuery = UrnetworkDesktopLocationQuery(query) { query = it },
        onLocationChange = { location ->
            if (urNetworkSettingsBlocked()) {
                false
            } else {
                saveLocalizedPreferenceChange(
                    userPreferences.copy(urNetworkLocation = location),
                    "desktop_pref_ur_region",
                )
            }
        },
        onPerformanceChange = { settings ->
            if (urNetworkSettingsBlocked()) {
                false
            } else {
                saveLocalizedPreferenceChange(
                    userPreferences.copy(urNetworkPerformance = settings),
                    "desktop_pref_ur_mode",
                )
            }
        },
    )
}

private fun DesktopAppState.urNetworkSettingsBlocked(): Boolean =
    desktopBackupRestoring || desktopBackupBusy || desktopBackupRecoveryRequired

private fun DesktopAppState.saveUrnetworkProvideNetwork(network: UrnetworkDesktopProvideNetwork): Boolean {
    if (urNetworkSettingsBlocked()) return false
    return saveLocalizedPreferenceChange(
        userPreferences.copy(urNetworkProvideNetwork = network),
        "desktop_pref_ur_mode",
    )
}

internal suspend fun loadUrnetworkTrafficHistory(
    history: UrnetworkDesktopTrafficHistory,
    dailyBytesState: MutableState<List<SharedTrafficDay>>,
    lastRecording: State<Pair<java.time.LocalDate, Long>?>,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    var loadedDate: java.time.LocalDate? = null
    while (true) {
        val today = java.time.LocalDate.now()
        if (today != loadedDate) {
            val recordingAtStart = lastRecording.value
            withContext(ioDispatcher) { runCatching { history.load(today) } }.onSuccess { days ->
                // A live recording can publish a newer file snapshot while this read returns to the UI.
                if (lastRecording.value === recordingAtStart) {
                    dailyBytesState.value = days
                    loadedDate = today
                }
            }
        }
        delay(60_000)
    }
}

@Composable
internal fun DesktopAppState.AppSplitTunnel(modifier: Modifier) {
    val language = ru.ozero.desktop.settings.LocalDesktopLanguageTag.current
    fun text(key: String) = ru.ozero.shared.routing.routingEditorText(key, language)
    DesktopRoutingScreen(
        modifier = modifier,
        scrollState = splitTunnelScrollState,
        state = routingEditor,
        dnsPresetId = userPreferences.dnsPresetId,
        onOpenDns = { navigationState.openDestinationFromCurrentTab(SettingsDestination.Dns) },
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
                onSuccess = { routingEditor.showMessage(text("copied")) },
                onFailure = {
                    routingEditor.showMessage(text("copy_failed"))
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
                    splitTunnelError = text("mode_failed")
                }
        },
    )
}
