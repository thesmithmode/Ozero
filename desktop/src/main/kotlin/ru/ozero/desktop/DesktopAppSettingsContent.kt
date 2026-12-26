package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopServices
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopAutoStartDisableReceipt
import ru.ozero.desktop.settings.PendingXdgDisableResult
import ru.ozero.desktop.settings.captureXdgDisableReceipt
import ru.ozero.desktop.settings.finishPendingXdgDisable
import ru.ozero.desktop.settings.retirePendingXdgDisable
import ru.ozero.desktop.settings.enableVerified
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DesktopAboutScreen
import ru.ozero.desktop.settings.DesktopAutoModeSettingsScreen
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.startGfVpnPacks
import ru.ozero.desktop.settings.DesktopGfVpnActions
import ru.ozero.desktop.settings.DesktopGfVpnCatalogState
import ru.ozero.desktop.settings.DesktopGfVpnScreenFeedback
import ru.ozero.desktop.settings.DesktopGfVpnSettingsScreen
import ru.ozero.desktop.settings.desktopMoveAutoChoice
import ru.ozero.desktop.settings.desktopString
import ru.ozero.desktop.settings.DesktopLanguageScreen
import ru.ozero.desktop.settings.DesktopLogExport
import ru.ozero.desktop.settings.DesktopMasqueSettingsScreen
import ru.ozero.desktop.settings.DesktopOperaSettingsScreen
import ru.ozero.desktop.settings.DesktopRoutingScreen
import ru.ozero.desktop.settings.DesktopRoutingValueChecker
import ru.ozero.desktop.settings.DesktopRunningProcesses
import ru.ozero.desktop.settings.DesktopTrafficStatsScreen
import ru.ozero.desktop.settings.FptnDesktopSettingsScreen
import ru.ozero.desktop.settings.FptnDesktopServerSelection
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
import ru.ozero.desktop.vpn.core.DesktopVpnController

@Composable
internal fun DesktopAppState.AppSettings(modifier: Modifier) {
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
    } else if (settingsDestination == SettingsDestination.Warp || settingsDestination == SettingsDestination.Masque) {
        AppSettingsWarpTransports(modifier)
    } else if (settingsDestination == SettingsDestination.AutoMode) {
        AppSettingsAutoMode(modifier)
    } else if (settingsDestination == SettingsDestination.Opera) {
        AppSettingsOpera(modifier)
    } else if (settingsDestination == SettingsDestination.GfVpn) {
        AppSettingsGfVpn(modifier)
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
            onImport = this::importDesktopBackupCategories,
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

internal fun DesktopAppState.updateAutoStartPreference(enabled: Boolean) {
    if (preferenceGenerationBlocked) return
    val updated = userPreferences.copy(autoConnect = enabled)
    runCatching {
        val registrationChanges = if (enabled) {
            !autoStartManager.isRegisteredForCurrentLauncher()
        } else {
            autoStartManager.isEnabled()
        }
        val receipt = if (!enabled && registrationChanges) autoStartManager.captureXdgDisableReceipt() else null
        val before = preferencesStore.snapshot()
        try {
            // The false preference and pending Linux receipt must be one atomic write.
            if (receipt == null) {
                preferencesStore.save(updated)
            } else {
                preferencesStore.save(updated, onboardingPending = false, pendingDisable = receipt)
            }
            if (registrationChanges) changeLoginRegistration(enabled, before, receipt)
        } finally {
            before?.fill(0)
        }
        // The entry is already removed; a receipt cleanup error must not roll the preference back.
        receipt?.let { pending ->
            runCatching { autoStartManager.finishPendingXdgDisable(preferencesStore, pending) }.exceptionOrNull()
        }
    }.onSuccess { cleanupFailure ->
        userPreferences = updated
        // Re-enabling the preference schedules the next login, not the previously cancelled one.
        if (!enabled) autoConnectStartupHandled = true
        autoStartError = cleanupFailure?.let {
            "Не удалось завершить отключение автозапуска. Повторная проверка при запуске."
        }
    }.onFailure { failure ->
        autoStartError = failure.message ?: "Не удалось сохранить настройку запуска при входе."
    }
}

private fun DesktopAppState.changeLoginRegistration(
    enabled: Boolean,
    before: ByteArray?,
    receipt: DesktopAutoStartDisableReceipt?,
) {
    try {
        when {
            enabled -> autoStartManager.enableVerified()
            receipt == null -> autoStartManager.disable()
            else -> {
                preferencesStore.pendingAutoStartDisable.confirmDurable(receipt)
                if (autoStartManager.retirePendingXdgDisable(receipt) == PendingXdgDisableResult.CHANGED) {
                    throw java.io.IOException("Запись автозапуска Ozero изменилась. Она не была удалена.")
                }
            }
        }
    } catch (failure: Exception) {
        try {
            preferencesStore.restoreSnapshot(before)
        } catch (rollback: Exception) {
            failure.addSuppressed(rollback)
            throw java.io.IOException("Не удалось вернуть прежнюю настройку запуска при входе.", failure)
        }
        throw failure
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
        onOpenSplitTunnel = { navigationState.openSettingsTab(DesktopTab.SplitTunnel) },
        onNavigate = navigationState::openSettingsDestination,
    )
}

internal fun singboxTunStatusKey(owner: String?, access: DesktopHomeAccess): String? {
    if (owner != SINGBOX_ENGINE_ID && owner != "byedpi-singbox") return null
    return when (access) {
        DesktopHomeAccess.Confirmed -> "main_status_connected"
        DesktopHomeAccess.Checking -> "desktop_status_checking"
        DesktopHomeAccess.Recovering -> "desktop_status_network_recheck"
        DesktopHomeAccess.Unconfirmed, DesktopHomeAccess.RecoveryExhausted -> "desktop_status_unconfirmed"
        DesktopHomeAccess.Failed -> "main_status_failed"
        else -> null
    }
}

@Composable
private fun DesktopAppState.AppSettingsSingbox(modifier: Modifier) {
    var savedPreview by remember { mutableStateOf<SingboxDesktopProfile?>(null) }
    val hasSubscriptionSelection = hasSelectedSingboxSubscription
    LaunchedEffect(
        profile, userPreferences.lastEngineId, userPreferences.selectedServerId, hasSubscriptionSelection,
    ) {
        savedPreview = if (
            profile == null &&
            userPreferences.lastEngineId != SINGBOX_ENGINE_ID &&
            !hasSubscriptionSelection
        ) {
            runCatching { singboxProfileStore.load()?.takeIf { canPreviewSavedSingbox(it) } }
                .onFailure { singboxImportError = "Не удалось безопасно прочитать сохранённый локальный профиль." }
                .getOrNull()
        } else {
            null
        }
    }
    val autoPlan = if (singboxAutomaticSelected) singboxAutomaticPlan else null
    SingboxProfileSettingsScreen(
        modifier = modifier,
        scrollState = singboxSettingsScrollState,
        profile = profile ?: savedPreview,
        profileId = profileId ?: savedPreview?.desktopSelectionId(),
        savedProfileId = savedProfileId?.takeUnless {
            userPreferences.isLocalSingboxSelection() &&
                profile != null &&
                profile?.sourceJson != persistedLocalSingboxProfile?.sourceJson
        },
        importError = singboxImportError,
        preferencesError = profileSaveError,
        connectionSnapshot = connectionSnapshot,
        subscriptionState = SingboxSubscriptionState(
            subscriptions = subscriptionGroups,
            subscriptionStoreAvailable = subscriptionStoreAvailable,
            refreshingSubscriptionId = refreshingSubscriptionId,
            subscriptionError = subscriptionError,
            anotherSessionActive = cachedSingboxSelectionBlocked(includeLive = false),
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
            onProbe = ::startSingboxServerProbe,
            onStopProbe = ::stopSingboxServerProbe,
            onProbeTimeout = ::saveSingboxProbeTimeout,
        ),
        selection = SingboxSubscriptionSelection(
            selectedSubscriptionProfileId = selectedSubscriptionProfileId,
            chainProfileIds = userPreferences.singboxChainProfileIds,
            onChainProfileToggle = { id, enabled -> changeSingboxChainMember(id, enabled) },
            onMoveChainProfile = ::moveSingboxChainMember,
            onRemoveMissingChainProfile = { id -> changeSingboxChainMember(id, add = false, missingOnly = true) },
            sortSubscriptionProfilesByName = userPreferences.singboxSortByName,
            onSubscriptionProfileSortChanged = setSubscriptionProfileSortByName,
            onSelectSubscriptionProfile = { selectSubscriptionProfile(it) },
            automaticSelected = singboxAutomaticSelected,
            automaticCandidateCount = autoPlan?.getOrNull()?.candidateCount ?: 0,
            automaticUnavailable = autoPlan?.isFailure == true,
            onSelectAutomatic = { selectAutomaticSingbox() },
        ),
        onSelectImportedProfile = { importedProfile ->
            if (!singboxProfileChangeBlocked()) {
                profile = importedProfile
                singboxImportError = null
                profileError = null
                profileSaveError = null
                subscriptionError = null
            }
        },
        onImport = importSingboxProfile,
        onSaveSelection = {
            val preview = savedPreview
            if (profile == null && preview != null) saveSavedSingboxPreview(preview) else saveSingboxProfileSelection()
        },
    )
}

@Composable
private fun DesktopAppState.AppSettingsFptn(modifier: Modifier) {
    val shared = proxyConnectionSnapshot.sharedPolicyOwns("fptn")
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
        state = if (shared) proxyConnectionSnapshot.state else fptnSnapshot.state,
        operationPending = fptnSnapshot.operationPending,
        failure = fptnServerPreferenceError ?: proxyConnectionSnapshot.errorMessage.takeIf { shared }
            ?: fptnSnapshot.errorMessage,
        onImport = importFptnToken,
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
        onConnect = connectFptn,
        onDisconnect = {
            cancelHomeSwitch()
            disconnectFptn()
        },
    )
}

@Composable
private fun DesktopAppState.AppSettingsByeDpi(modifier: Modifier) {
    var strategyOpen by remember { mutableStateOf(false) }
    if (strategyOpen) {
        LaunchedEffect(Unit) { loadByeDpiStrategyHistory() }
        DesktopByeDpiStrategyScreen(
            modifier, byeDpiStrategyState,
            canStart = !settingsChangeBlocked && byeDpiCapabilities.availableForFullTunnel,
            canApply = !settingsChangeBlocked,
            onBack = { strategyOpen = false },
            onStart = ::startByeDpiStrategyProbe,
            onStop = ::stopByeDpiStrategyProbe,
            onApply = ::applyByeDpiStrategyResult,
            onShowPrevious = ::showPreviousByeDpiStrategyHistory,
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
        available = byeDpiCapabilities.availableForFullTunnel,
        unavailableReason = byeDpiCapabilities.reason,
        state = byeDpiScreenState,
        failure = if (byeDpiStrategyBlocksConnection) {
            desktopProbeBusyMessage
        } else if (policyByeDpiSession || shared) {
            proxyConnectionSnapshot.errorMessage
        } else {
            byeDpiFailure
        },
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
        settingsEditable = byeDpiScreenState == DesktopVpnController.State.STOPPED &&
            !shared &&
            !byeDpiOperationPending &&
            !proxyConnectionSnapshot.operationPending &&
            !byeDpiStrategyBlocksConnection,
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
internal fun DesktopAppState.AppSettingsWarp(modifier: Modifier, transportControls: @Composable () -> Unit) {
    val shared = proxyConnectionSnapshot.sharedPolicyOwns("warp")
    WarpProfileSettingsScreen(
        onBack = navigationState::back,
        runtimeSupport = warpRuntimeSupport,
        modifier = modifier,
        scrollState = warpSettingsScrollState,
        profiles = warpProfiles,
        selectedProfileId = selectedWarpProfileId,
        importError = warpProfileError,
        connectionSnapshot = if (shared) {
            warpConnectionSnapshot.copy(
                errorMessage =
                proxyConnectionSnapshot.errorMessage ?: warpConnectionSnapshot.errorMessage
            )
        } else {
            warpConnectionSnapshot
        },
        registrationInProgress = warpRegistrationInProgress,
        registrationProgress = warpRegistrationProgress,
        registrationCurrent = warpRegistrationCurrent,
        registrationTotal = warpRegistrationTotal,
        cooldownRemainingMs = warpCooldownRemainingMs,
        actions = WarpProfileActions(
            transportControls = transportControls,
            onGenerate = generateWarpProfile,
            onGenerateFromCyberportal = generateWarpProfileFromCyberportal,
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
                if (policyRuntime.disconnectIfOwnedBy("warp") == null) {
                    if (policyRuntime.snapshot().sharedPolicyOwns("warp")) {
                        warpProfileError = SHARED_POLICY_ENGINE_MESSAGE
                    } else {
                        warpConnection.disconnect()
                    }
                }
            },
            onCreateCopy = createWarpProfileCopy,
            onSelect = selectManualWarpProfile,
            onEdit = editWarpProfile,
            onDelete = deleteWarpProfile,
            onRetryRuntime = if (ui.warpRuntimeSupport == null) ({ warpProbeGeneration++ }) else null,
            sharedPolicy = shared,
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
            { enableUrnetworkAuto() }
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
            val reordered = desktopMoveAutoChoice(current, engineId, delta)
            if (reordered != current) {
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
internal fun DesktopAppState.AppSettingsMasque(modifier: Modifier) {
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
internal fun DesktopAppState.AppSettingsGfVpn(modifier: Modifier) {
    DesktopGfVpnSettingsScreen(
        modifier = modifier,
        scrollState = gfVpnSettingsScrollState,
        showTitle = false,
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
                .takeIf { gfVpnSessionActive || gfVpnSharedPolicyOwned } ?: gfVpnAutoRefreshError,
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
            onQuickStart = if (loadedGfVpnSettings.isSuccess) {
                { chosen ->
                    startGfVpnPacks(
                        current = gfVpnSettings,
                        published = gfVpnPublicPacks,
                        chosen = chosen,
                        save = { next ->
                            saveGfVpnSettings(next)
                            gfVpnSettings == next && gfVpnError == null
                        },
                        connect = connectGfVpn,
                    )
                }
            } else {
                null
            },
            onConnect = connectGfVpn,
            onOpenSplitTunnel = { navigationState.openSettingsTab(DesktopTab.SplitTunnel) },
            onDisconnect = {
                val owner = gfVpnStartOwner
                if (owner != null) {
                    gfVpnStartCancelling = true
                    cancelGfVpnStart(owner)
                } else {
                    cancelHomeSwitch()
                    cancelDesktopIpMetadataLookup()
                    policyRuntime.disconnectIfOwnedBy(GFVPN_ENGINE_ID)
                }
            },
        ),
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
    var query by remember { mutableStateOf("") }
    var services by remember { mutableStateOf<UrnetworkDesktopServices?>(null) }
    val connected = userPreferences.urNetworkTermsAccepted &&
        urNetworkSnapshot.state in setOf(
            UrnetworkDesktopConnection.State.CONNECTED, UrnetworkDesktopConnection.State.VERIFIED,
        )
    LaunchedEffect(connected, query) {
        services = if (connected) {
            services?.copy(
                locations = emptyList(),
                locationLoad = ru.ozero.desktop.engines.urnetwork.UrnetworkServiceLoad.LOADING
            )
        } else {
            null
        }
        if (connected) {
            delay(250)
            while (true) {
                services = withContext(Dispatchers.IO) { urNetworkConnection.serviceSnapshot(query) }
                delay(1_000)
            }
        }
    }
    UrnetworkDesktopSettingsScreen(
        modifier = modifier,
        termsAccepted = userPreferences.urNetworkTermsAccepted,
        connection = urNetworkSnapshot,
        runtimeSupported = UrnetworkDesktopHostAdapter.isSupportedPlatform(),
        onAcceptTerms = ::acceptUrnetworkTerms,
        performance = userPreferences.urNetworkPerformance,
        performanceEditable = !desktopBackupRestoring && !desktopBackupBusy && !desktopBackupRecoveryRequired,
        services = services,
        selectedLocation = userPreferences.urNetworkLocation,
        locationQuery = query,
        onLocationQueryChange = { query = it },
        onLocationChange = { location ->
            if (desktopBackupRestoring || desktopBackupBusy || desktopBackupRecoveryRequired) {
                false
            } else {
                savePreferenceChange(
                    userPreferences.copy(urNetworkLocation = location),
                    "Не удалось сохранить регион URnetwork."
                )
            }
        },
        onPerformanceChange = { settings ->
            if (desktopBackupRestoring || desktopBackupBusy || desktopBackupRecoveryRequired) {
                false
            } else {
                savePreferenceChange(
                    userPreferences.copy(urNetworkPerformance = settings),
                    "Не удалось сохранить настройки режима URnetwork.",
                )
            }
        },
    )
}

@Composable
internal fun DesktopAppState.AppSplitTunnel(modifier: Modifier) {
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
