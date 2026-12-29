package ru.ozero.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.desktopString
import ru.ozero.desktop.settings.resolveDesktopWarpProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.core.cancelCurrentKaringHandover

private fun DesktopAppState.cancelHomeConnect(access: DesktopHomeAccess) {
    clearHomeSwitch()
    cancelDesktopIpMetadataLookup()
    val cancelled = when {
        autoConnectPending -> autoConnectCoordinator.cancel()
        cancelCurrentKaringHandover() -> true
        manualProxyOwner.snapshot().state == DesktopVpnController.State.STARTING ->
            cancelEngineStart(DesktopEngineOption.SINGBOX.name)
        access == DesktopHomeAccess.Checking -> policyRuntime.cancelConnect()
        engineSwitch.cancelDuringCleanup() -> true
        proxyConnectionSnapshot.operationPending &&
            !proxyConnectionSnapshot.disconnecting ->
            DesktopEngineOption.entries.firstOrNull { option ->
                option.name.equals(proxyConnectionSnapshot.engineId, ignoreCase = true)
            }?.let { cancelEngineStart(it.name) }
                // A chain or unknown policy does not identify a single engine attempt.
                ?: policyRuntime.cancelConnect()
        warpRegistrationInProgress -> cancelWarpConnect()
        warpConnectionSnapshot.operationPending -> warpConnection.cancelConnect()
        fptnSnapshot.operationPending -> fptnConnection.cancelConnect()
        byeDpiOperationPending -> cancelEngineStart(DesktopEngineOption.BYEDPI.name)
        urNetworkSnapshot.state == UrnetworkDesktopConnection.State.STARTING ->
            cancelEngineStart(DesktopEngineOption.URNETWORK.name)
        connectionSnapshot.operationPending -> connection.cancelConnect()
        else -> false
    }
    if (cancelled) {
        connectProgress?.requestCancellation()
    } else {
        profileErrorMessage.setResource("desktop_action_connection_finished")
        recordDesktopEvent(DesktopLogStore.Level.WARN, "Connection", checkNotNull(profileError))
    }
}

internal fun DesktopAppState.disconnectHomeOther() {
    cancelHomeSwitch()
    cancelDesktopIpMetadataLookup()
    // The monitor may still show a previous owner after a completed rollback.
    val policy = policyRuntime.snapshot()
    val owner = policy.engineId
    when {
        manualProxyOwner.snapshot().state != DesktopVpnController.State.STOPPED -> disconnectHomeManualProxy()
        owner == "fptn" -> disconnectFptn()
        owner != null -> policyRuntime.disconnectIfOwnedBy(owner)
        urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED -> disconnectHomeUrnetwork()
        fptnSnapshot.state != DesktopVpnController.State.STOPPED || fptnSnapshot.operationPending -> disconnectFptn()
        byeDpiState != DesktopVpnController.State.STOPPED || byeDpiOperationPending -> disconnectByeDpi()
        policy.state != DesktopVpnController.State.STOPPED || policy.operationPending -> policyRuntime.disconnect()
        else -> warpConnection.disconnect()
    }
}

private fun DesktopAppState.disconnectHomeManualProxy() {
    coroutineScope.launch {
        val stopped = withContext(Dispatchers.IO) { manualProxyOwner.stop() }
        manualProxySnapshot = manualProxyOwner.snapshot()
        if (!stopped) profileErrorMessage.setResource("desktop_action_proxy_stop_failed")
    }
}

private fun DesktopAppState.disconnectHomeUrnetwork() {
    coroutineScope.launch {
        runCatching {
            withContext(Dispatchers.IO) { urNetworkConnection.disconnect() }
        }.onFailure {
            reportUrnetworkDisconnectFailure(it)
        }
        urNetworkSnapshot = urNetworkConnection.snapshot()
    }
}

internal fun DesktopAppState.reportUrnetworkDisconnectFailure(failure: Throwable) {
    recordDesktopFailure("URnetwork", "Disconnect failed", failure)
    profileErrorMessage.setResource("desktop_action_urnetwork_disconnect_failed")
}

internal fun DesktopAppState.homeOtherSession(): DesktopHomeOtherSession {
    val proxy = proxyConnectionSnapshot
    val pending = homeOtherOperationPending(proxy.operationPending)
    fun session(label: String, state: DesktopVpnController.State) = DesktopHomeOtherSession(
        active = true,
        label = label,
        // An egress engine may stay VERIFIED while its outer policy route is already being removed.
        state = if (proxy.isStoppingPolicyFor(label)) {
            DesktopVpnController.State.STOPPING
        } else {
            state
        },
        operationPending = pending,
    )

    return when {
        manualProxySnapshot.state != DesktopVpnController.State.STOPPED ->
            session("Proxy", manualProxySnapshot.state)
        autoConnectPending ->
            session(desktopEngineLogLabel(userPreferences.manualEngineId), DesktopVpnController.State.STARTING)
        urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED ->
            session("URnetwork", urNetworkSnapshot.state.toVpnControllerState())
        fptnSnapshot.state != DesktopVpnController.State.STOPPED || fptnSnapshot.operationPending ->
            session("FPTN", fptnSnapshot.state)
        proxy.engineId == "byedpi-singbox" &&
            (proxy.operationPending || proxy.state != DesktopVpnController.State.STOPPED) ->
            session("byedpi-singbox", proxy.state)
        byeDpiState != DesktopVpnController.State.STOPPED || byeDpiOperationPending ->
            session("ByeDPI", byeDpiState)
        proxy.operationPending || proxy.state != DesktopVpnController.State.STOPPED ->
            session(if (warpSessionBusy) "WARP" else proxy.engineId ?: "Proxy", proxy.state)
        warpSessionBusy -> session("WARP", warpConnectionSnapshot.state.toVpnControllerState())
        else -> DesktopHomeOtherSession(false, null, DesktopVpnController.State.STOPPED, pending)
    }
}

private fun DesktopAppState.homeOtherOperationPending(proxyOperationPending: Boolean): Boolean =
    manualProxySnapshot.state == DesktopVpnController.State.STARTING ||
        fptnSnapshot.operationPending ||
        byeDpiOperationPending ||
        warpConnectionSnapshot.operationPending ||
        proxyOperationPending ||
        autoConnectPending ||
        urNetworkSnapshot.state in setOf(
            UrnetworkDesktopConnection.State.STARTING,
            UrnetworkDesktopConnection.State.STOPPING,
        )

internal val DesktopAppState.preferenceGenerationBlocked: Boolean get() =
    desktopBackupRestoring || desktopBackupRecoveryRequired || subscriptionCatalogCommitting

internal fun DesktopAppState.savePreferenceChange(
    updated: DesktopUserPreferences,
    error: String,
    reportError: (String?) -> Unit = { profileSaveError = it },
): Boolean {
    // A queued settings callback must not overwrite a generation owned by restore or catalog commit.
    if (preferenceGenerationBlocked) return false
    return runCatching { preferencesStore.save(updated) }
        .onSuccess {
            userPreferences = updated
            reportError(null)
        }
        .onFailure { reportError(error) }
        .isSuccess
}

internal fun DesktopAppState.saveLocalizedPreferenceChange(
    updated: DesktopUserPreferences,
    errorKey: String,
    errorMessage: DesktopLocalizedMessageState = profileSaveErrorMessage,
): Boolean = savePreferenceChange(updated, errorKey) { error ->
    if (error == null) errorMessage.value = null else errorMessage.setResource(error)
}

private fun DesktopAppState.saveManualEngine(engineId: String?) = saveLocalizedPreferenceChange(
    userPreferences.copy(manualEngineId = engineId),
    "desktop_action_engine_save",
)

internal fun DesktopAppState.saveIpv6Preference(enabled: Boolean) {
    if (backupImportBlocked) return
    saveLocalizedPreferenceChange(
        userPreferences.copy(ipv6Enabled = enabled),
        "desktop_action_ipv6_save",
        errorMessage = ipv6SaveErrorMessage,
    )
}

internal fun DesktopAppState.selectManualEngine(
    engineId: String?,
    startSwitch: () -> Unit = { connectDesktopEngine() },
): Boolean {
    val selectedEngineId = userPreferences.effectiveManualEngineId(engineId)
    val previous = userPreferences.manualEngineId
    val other = homeOtherSession()
    val state = if (other.active) other.state else connectionSnapshot.state
    if (!saveManualEngine(selectedEngineId)) return false
    if (selectedEngineId != previous) {
        homeDismissedFailure = state == DesktopVpnController.State.FAILED ||
            warpConnectionSnapshot.state == DesktopWarpConnection.State.FAILED
    }
    warpConnection.clearRecoverableFailure()
    profileError = null
    warpProfileError = null
    if (selectedEngineId == previous) return true
    val target = homeSelectionSwitchTarget(previous, selectedEngineId, state)
    requestHomeSelectionSwitch(selectedEngineId, previous, target, startSwitch)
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
        desktopEngineAvailable(candidate)
    }
    return target?.takeUnless {
        it == DesktopEngineOption.WARP.name && resolveDesktopWarpProfile(warpProfiles, preferredWarpProfileId) == null
    }
}

private fun DesktopAppState.clearHomeSwitch() {
    homeSwitchQueued = false
    homeSwitchSelection = null
}

internal fun DesktopAppState.cancelHomeSwitch() {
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
    if (target == null && !shouldReplacePendingAutoSelection(previous, engineId, autoConnectPending)) {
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
    onRefreshIp = refreshDesktopHomeIp,
    onAutoConnectUnavailable = {
        autoStartErrorMessage.setResource("desktop_action_autoconnect_unavailable")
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

private fun DesktopHomeOtherSession.visibleOnHome(
    dismissedFailure: Boolean,
    warp: DesktopWarpConnection.Snapshot,
): DesktopHomeOtherSession {
    val dismissed = dismissedFailure && state == DesktopVpnController.State.FAILED
    val warpStopped = warp.state == DesktopWarpConnection.State.STOPPED &&
        !warp.operationPending &&
        !warp.sessionPresent
    val stoppedWarp = label == "WARP" && warpStopped && state != DesktopVpnController.State.STOPPING
    return if (dismissed || stoppedWarp) {
        DesktopHomeOtherSession(false, null, DesktopVpnController.State.STOPPED, false)
    } else {
        this
    }
}

private fun DesktopAppState.homeRetryCleanupComplete(): Boolean {
    if (manualProxyOwner.snapshot().state != DesktopVpnController.State.STOPPED) return false
    if (urNetworkSnapshot.state != UrnetworkDesktopConnection.State.FAILED) return homeFailureCleanupComplete
    // A failed URnetwork startup can release its last target after the attempt result has been
    // published. The next selection may proceed only after both the target and policy are free.
    val policy = proxyConnectionSnapshot
    val policyReleased = policy.homeRetryPolicyReleased()
    val noPendingOperation = homeRetryHasNoPendingOperation(policy.disconnecting)
    val othersStopped = homeRetryOtherSessionsStopped()
    val cancelledAndIdle = homeCancelledAttempt && noPendingOperation && othersStopped
    if (cancelledAndIdle && cancelledUrnetworkOwnersStopped()) return true
    if (!policyReleased || !noPendingOperation || !othersStopped) return false
    return (homeFailureCleanupComplete || homeDismissedFailure) &&
        !urNetworkSnapshot.cleanupPending &&
        !urNetworkConnection.snapshot().cleanupPending
}

private fun DesktopProxyConnection.Snapshot.homeRetryPolicyReleased(): Boolean =
    state == DesktopVpnController.State.STOPPED &&
        !operationPending &&
        engineId == null &&
        reservedEngineIds.isEmpty()

private fun DesktopAppState.homeRetryHasNoPendingOperation(policyDisconnecting: Boolean): Boolean =
    !connectionSnapshot.operationPending &&
        !fptnSnapshot.operationPending &&
        !byeDpiOperationPending &&
        !policyDisconnecting

private fun DesktopAppState.homeRetryOtherSessionsStopped(): Boolean =
    manualProxyOwner.snapshot().state == DesktopVpnController.State.STOPPED &&
        connectionSnapshot.state == DesktopVpnController.State.STOPPED &&
        fptnSnapshot.state == DesktopVpnController.State.STOPPED &&
        byeDpiState == DesktopVpnController.State.STOPPED &&
        !warpSessionBusy

private fun DesktopAppState.cancelledUrnetworkOwnersStopped(): Boolean {
    val policy = policyRuntime.snapshot()
    val urnetwork = urNetworkConnection.snapshot()
    val policyIdle = !policy.operationPending && !policy.disconnecting
    val policyReleased = policy.engineId == null && policy.reservedEngineIds.isEmpty()
    val policyStopped = policy.state == DesktopVpnController.State.STOPPED && policyIdle && policyReleased
    val urnetworkStopped = urnetwork.state == UrnetworkDesktopConnection.State.STOPPED && !urnetwork.cleanupPending
    return policyStopped && urnetworkStopped
}

internal fun DesktopAppState.homeModel(
    access: DesktopHomeAccess,
    policyResult: LinuxPolicyProbeResult?,
): DesktopHomePageModel {
    // Detailed failures are recorded by the connection monitor. The home only presents state.
    val cleanupComplete = homeRetryCleanupComplete()
    val connection = connectionSnapshot.copy(errorMessage = null)
    val warp = warpConnectionSnapshot.copy(
        errorMessage = warpConnectionSnapshot.errorMessage.takeIf {
            warpConnectionSnapshot.state == DesktopWarpConnection.State.FAILED &&
                !(homeDismissedFailure && cleanupComplete)
        }?.let {
            DesktopUiText.render(it, DesktopStrings.resolveTag(userPreferences.languageTag))
        },
    )
    val rawOther = homeOtherSession()
    val selectionChangedAfterFailure = homeDismissedFailure &&
        (if (rawOther.active) rawOther.state else connection.state) == DesktopVpnController.State.FAILED &&
        !(if (rawOther.active) rawOther.operationPending else connection.operationPending)
    val dismissedFailure = selectionChangedAfterFailure && cleanupComplete
    val other = rawOther.visibleOnHome(dismissedFailure, warp)
    val dismissedConnection = dismissedFailure && connection.state == DesktopVpnController.State.FAILED
    val visibleConnection = if (dismissedConnection) {
        connection.copy(state = DesktopVpnController.State.STOPPED, errorMessage = null)
    } else {
        connection
    }
    val runtime = activeEngineId.takeUnless { selectionChangedAfterFailure }
    return DesktopHomePageModel(
        profileError = profileError,
        session = DesktopHomePageSession(
            connection = DesktopHomePageConnection(
                snapshot = visibleConnection,
                activeProxyEndpoint = manualProxySnapshot.endpoint.takeUnless { dismissedFailure },
                proxyMode = manualProxySnapshot.state != DesktopVpnController.State.STOPPED,
                proxyState = manualProxySnapshot.state,
                ipMetadata = desktopHomeIpMetadata(
                    access,
                    runtime,
                    policyResult,
                    desktopConnectionIpMetadata,
                    policyRuntime.currentPolicySession,
                ),
            ),
            warpSnapshot = warp,
            otherSession = other,
            liveTraffic = liveTraffic,
            access = access,
            switching = homeSwitchSelection != null,
            switchingFrom = homeSwitchSelection?.from,
        ),
        controls = homeControls(runtime, if (other.active) other.state else visibleConnection.state),
        autoConnectAtLaunch = autoConnectAtLaunch &&
            userPreferences.autoConnect &&
            !autoConnectStartupHandled &&
            !awaitingWarp &&
            !desktopBackupRestoring,
        showCancelConnect = homeShowsCancel(access),
        progress = connectProgress,
        failureCleanupComplete = cleanupComplete,
        policyGuidance = (policyResult as? LinuxPolicyProbeResult.Unavailable)?.takeIf {
            it.kind == LinuxPolicyProbeResult.UnavailableKind.REGIONAL_RULE_AMBIGUOUS
        }?.message,
    )
}

private fun DesktopAppState.homeControls(runtime: String?, state: DesktopVpnController.State) = DesktopHomePageControls(
    manualEngineId = userPreferences.manualEngineId,
    uiSelectedEngineId = if (homeSwitchSelection != null) {
        homeSwitchSelection?.engineId
    } else {
        desktopHomeSelectedEngine(userPreferences.manualEngineId, runtime, state)
    },
    engineAutoPriority = userPreferences.engineAutoPriority,
    selectedEngineAvailable = !awaitingWarp &&
        (
            userPreferences.effectiveManualEngineId()?.let(desktopEngineAvailable)
                ?: userPreferences.engineAutoPriority.any(desktopEngineAvailable)
            ),
    gfVpnSupported = gfVpnController.supported,
    selectedEngineSupported = userPreferences.effectiveManualEngineId()?.let(desktopEngineSupported) == true,
)

@Composable
internal fun DesktopAppState.DesktopAppContent() {
    if (desktopBackupRecoveryRequired) {
        DesktopBackupRecoveryRequiredScreen(desktopBackupBusy)
        return
    }
    DesktopVpnTakeoverEffect()
    OzeroDesktopTheme(languageTag = DesktopStrings.resolveTag(userPreferences.languageTag)) {
        Surface(
            modifier = Modifier.fillMaxSize()
                .onPreviewKeyEvent { desktopBackupRestoring }
                .pointerInput(desktopBackupRestoring) {
                    if (desktopBackupRestoring) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                            }
                        }
                    }
                },
            color = OzeroDesktopPalette.Bg0,
        ) {
            if (onboarding) {
                DesktopOnboardingScreen(
                    importBusy = desktopBackupBusy,
                    importMessage = desktopBackupMessage,
                    onImport = this::previewDesktopBackup,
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
            val takeover by takeoverBaseline.collectAsState()
            val access = homeAccess(policyResult, takeover)
                .let {
                    if (homeDismissedFailure && homeRetryCleanupComplete() && it == DesktopHomeAccess.Failed) {
                        DesktopHomeAccess.Standard
                    } else {
                        it
                    }
                }
            val home = homeModel(access, policyResult)
            val actions = homePageActions(access)
            // Startup belongs to the application, not to the currently visible tab.
            DesktopStartupAutoConnect(home, actions)
            LocalDesktopTray.current?.let { host ->
                DesktopTray(host, home.powerAction(), actions)
            }
            DesktopHomeSessionContent(access, home, actions)
        }
        LocalLinuxAuthPrompt.current?.let { request ->
            key(request) { LinuxAuthOverlay(request) }
        }
    }
}

@Composable
private fun DesktopAppState.DesktopHomeSessionContent(
    access: DesktopHomeAccess,
    home: DesktopHomePageModel,
    actions: DesktopHomePageActions,
) {
    DesktopSessionContent(access, checkPolicy = policyProbe != null || access == DesktopHomeAccess.Unconfirmed) {
        DesktopHomeBackground(access)
        Column(modifier = Modifier.fillMaxSize()) {
            var singboxAdvanced by remember(selectedTab, settingsDestination) { mutableStateOf(false) }
            var gfVpnAdvanced by remember(selectedTab, settingsDestination) { mutableStateOf(false) }
            val gfVpnPage = selectedTab == DesktopTab.Servers ||
                (selectedTab == DesktopTab.Settings && settingsDestination == SettingsDestination.GfVpn)
            val singboxPage = selectedTab == DesktopTab.Settings && settingsDestination == SettingsDestination.Singbox
            val warpPage = selectedTab == DesktopTab.Settings &&
                (settingsDestination == SettingsDestination.Warp || settingsDestination == SettingsDestination.Masque)
            val sharedHeaderDestinations = setOf(
                SettingsDestination.Servers,
                SettingsDestination.Language,
                SettingsDestination.About,
                SettingsDestination.Backup,
                SettingsDestination.Logs,
                SettingsDestination.TrafficStats,
                SettingsDestination.AutoMode,
                SettingsDestination.Opera,
                SettingsDestination.ByeDpi,
                SettingsDestination.Fptn,
                SettingsDestination.Urnetwork,
            )
            val sharedHeaderPage = selectedTab == DesktopTab.Settings && settingsDestination in sharedHeaderDestinations
            val settingsOverview = selectedTab == DesktopTab.Settings && settingsDestination == null
            val usesPageHeader = warpPage || sharedHeaderPage || singboxPage || settingsOverview
            if (selectedTab != DesktopTab.Home && !usesPageHeader) {
                DesktopHeader(
                    title = desktopAdvancedTitleKey(singboxPage, singboxAdvanced, gfVpnPage, gfVpnAdvanced)
                        ?.let { desktopString(it) } ?: desktopScreenTitle(selectedTab, settingsDestination),
                    actions = {
                        if (gfVpnPage && !gfVpnAdvanced) {
                            IconButton(onClick = { gfVpnAdvanced = true }) {
                                Icon(Icons.Filled.Settings, contentDescription = desktopString("gfvpn_advanced_title"))
                            }
                        }
                    },
                    onBack = {
                        when {
                            singboxAdvanced -> singboxAdvanced = false
                            gfVpnAdvanced -> gfVpnAdvanced = false
                            else -> navigationState.back()
                        }
                    },
                )
            }
            when (selectedTab) {
                DesktopTab.Home -> HomePage(
                    Modifier.weight(1f),
                    home,
                    actions,
                    dock = desktopHomeDock(selectedTab) {
                        navigationState.selectDockTab(it, home.controls.uiSelectedEngineId)
                    },
                )
                DesktopTab.Servers -> AppSettingsGfVpn(Modifier.weight(1f), gfVpnAdvanced) { gfVpnAdvanced = it }
                DesktopTab.SplitTunnel -> AppSplitTunnel(Modifier.weight(1f))
                DesktopTab.Settings -> AppSettings(
                    Modifier.weight(1f), singboxAdvanced, gfVpnAdvanced,
                    onSingboxAdvancedBack = { singboxAdvanced = false },
                    onSingboxBack = { navigationState.back() },
                    onSingboxAdvancedOpen = { singboxAdvanced = true },
                    onGfVpnAdvancedChanged = { gfVpnAdvanced = it },
                )
            }
        }
        HandoverPromptDialog()
    }
}

@Composable
private fun DesktopAppState.DesktopHomeBackground(access: DesktopHomeAccess) {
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
}

private fun desktopAdvancedTitleKey(
    singboxPage: Boolean,
    singboxAdvanced: Boolean,
    gfVpnPage: Boolean,
    gfVpnAdvanced: Boolean,
): String? = when {
    singboxPage && singboxAdvanced -> "singbox_advanced_title"
    gfVpnPage && gfVpnAdvanced -> "gfvpn_advanced_title"
    else -> null
}
