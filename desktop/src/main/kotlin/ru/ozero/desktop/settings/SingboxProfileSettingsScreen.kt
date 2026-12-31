package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.Instant
import okhttp3.HttpUrl.Companion.toHttpUrl
import ru.ozero.app.ui.settings.engines.SingboxAdvancedLabels
import ru.ozero.app.ui.settings.engines.SingboxAdvancedScreen
import ru.ozero.app.ui.settings.engines.SingboxAdvancedState
import ru.ozero.app.ui.settings.engines.LocalSingboxDialogPresentation
import ru.ozero.app.ui.settings.engines.SingboxConfirmDialog
import ru.ozero.app.ui.settings.engines.SingboxMainMenuAction
import ru.ozero.app.ui.settings.engines.SingboxSubscriptionEditorDialog
import ru.ozero.app.ui.settings.engines.SingboxSubscriptionFieldLabels
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.desktopSurfaceTextButtonColors
import ru.ozero.desktop.engines.singbox.DesktopServerProbeResult
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.enginewarp.DnsPresets

internal data class SingboxSubscriptionState(
    val subscriptions: List<DesktopSubscriptionGroup> = emptyList(),
    val subscriptionStoreAvailable: Boolean = true,
    val refreshingSubscriptionId: String? = null,
    val subscriptionError: String? = null,
    val addSubscriptionError: String? = null,
    val manualImportError: String? = null,
    val anotherSessionActive: Boolean = false,
    val profileChoicesBlocked: Boolean = anotherSessionActive,
    val probe: SingboxProbePresentation = SingboxProbePresentation(),
    val tunStatusKey: String? = null,
    val backgroundRefreshError: String? = null,
)

internal data class SingboxProbePresentation(
    val results: Map<String, DesktopServerProbeResult> = emptyMap(),
    val pending: Set<String> = emptySet(),
    val total: Int = 0,
    val running: Boolean = false,
    val cleanupPending: Boolean = false,
    val error: String? = null,
    val timeoutSeconds: Int = 3,
)

internal data class SingboxSubscriptionActions(
    val onImportManualLinks: (String, String) -> Boolean = { _, _ -> false },
    val onClearManualImportError: () -> Unit = {},
    val onAddSubscription: (String, String) -> Boolean = { _, _ -> false },
    val onRestoreSubscription: (DesktopSingboxPresetGroup) -> Boolean = { false },
    val onImportCyberportalCatalog: (() -> Boolean, () -> Unit) -> Unit = { _, _ -> },
    val onClearAddSubscriptionError: () -> Unit = {},
    val onEditSubscription: (String, String, String) -> Boolean = { _, _, _ -> false },
    val onRefreshSubscription: (String) -> Unit = {},
    val onRefreshAllSubscriptions: () -> Unit = {},
    val onCancelRefresh: (() -> Unit)? = null,
    val onRemoveSubscription: (String) -> Unit = {},
    val onMoveSubscription: (String, Int) -> Unit = { _, _ -> },
    val onAllowInsecureTlsRetry: (DesktopSubscriptionGroup) -> Unit = {},
    val onDisableInsecureTls: (String) -> Unit = {},
    val onToggleAutoUpdate: (String, Boolean) -> Unit = { _, _ -> },
    val onProbe: (String?) -> Unit = {},
    val onStopProbe: () -> Unit = {},
    val onProbeTimeout: (Int) -> Unit = {},
)

internal data class SingboxSubscriptionSelection(
    val byeDpiChainEnabled: Boolean = false,
    val byeDpiChainAvailable: Boolean = true,
    val onByeDpiChainChange: (Boolean) -> Unit = {},
    val selectedSubscriptionProfileId: String? = null,
    val chainProfileIds: List<String> = emptyList(),
    val onChainProfileToggle: (String, Boolean) -> Unit = { _, _ -> },
    val onMoveChainProfile: (String, Int) -> Unit = { _, _ -> },
    val onRemoveMissingChainProfile: (String, List<String>) -> Unit = { _, _ -> },
    val sortSubscriptionProfilesByName: Boolean = false,
    val onSubscriptionProfileSortChanged: (Boolean) -> Unit = {},
    val onSelectSubscriptionProfile: (DesktopSubscriptionProfile) -> Unit = {},
    val autoGroupId: String? = null,
    val excludedCountriesByGroup: Map<String, Set<String>> = emptyMap(),
    val pinnedProfileId: String? = null,
    val onSelectAutoGroup: (String) -> Unit = {},
    val onSetExcludedCountries: (String, Set<String>, (Boolean) -> Unit) -> Unit = { _, _, done -> done(false) },
    val onPinProfile: (DesktopSubscriptionProfile, Boolean) -> Unit = { _, _ -> },
    val onUnpinMissingProfile: (String) -> Unit = {},
    val automaticSelected: Boolean = false,
    val automaticUnavailable: Boolean = false,
    val onSelectAutomatic: () -> Unit = {},
)

internal data class SingboxSettingsAccess(
    val sessionIdle: Boolean,
    val refreshingId: String?,
    val storeAvailable: Boolean,
    val choicesAvailable: Boolean = sessionIdle,
) {
    val canImport: Boolean get() = sessionIdle && refreshingId == null
    val canSelectAutomatic: Boolean get() = choicesAvailable && storeAvailable
    val canEditChain: Boolean get() = choicesAvailable && storeAvailable && refreshingId == null
    val canEditSubscriptions: Boolean get() = canEditChain
    val canProbe: Boolean get() = canImport && storeAvailable

    fun canSelectCached(groupId: String): Boolean =
        choicesAvailable && storeAvailable && refreshingId != groupId

    companion object {
        fun from(snapshot: SingboxDesktopConnection.Snapshot, state: SingboxSubscriptionState): SingboxSettingsAccess =
            SingboxSettingsAccess(
                !state.anotherSessionActive &&
                    !state.probe.running &&
                    !state.probe.cleanupPending &&
                    snapshot.state == DesktopVpnController.State.STOPPED &&
                    !snapshot.operationPending &&
                    !snapshot.disconnecting,
                state.refreshingSubscriptionId,
                state.subscriptionStoreAvailable,
                choicesAvailable(snapshot, state),
            )
    }
}

private fun choicesAvailable(snapshot: SingboxDesktopConnection.Snapshot, state: SingboxSubscriptionState): Boolean =
    !state.profileChoicesBlocked &&
        !state.probe.running &&
        !state.probe.cleanupPending &&
        snapshot.state in setOf(
            DesktopVpnController.State.STOPPED, DesktopVpnController.State.ACTIVE_UNVERIFIED,
            DesktopVpnController.State.VERIFIED,
        ) &&
        !snapshot.operationPending &&
        !snapshot.disconnecting

internal fun canToggleChainProfile(
    profileId: String,
    selectedProfileId: String?,
    chainOrder: Int,
    chainFull: Boolean,
    enabled: Boolean,
): Boolean = enabled && selectedProfileId != null && profileId != selectedProfileId && (chainOrder >= 0 || !chainFull)

internal class DesktopSingboxDialogsState {
    val editor = SubscriptionEditor()
    var manualDialog by mutableStateOf(false)
    var manualName by mutableStateOf("")
    var manualInput by mutableStateOf("")
    var detailsId by mutableStateOf<String?>(null)
    var profileDialog by mutableStateOf(false)
    var statusDialog by mutableStateOf(false)
}

internal data class SingboxNavigationActions(
    val onAdvancedBack: () -> Unit = {},
    val onBack: () -> Unit = {},
    val onOpenAdvanced: () -> Unit = {},
)

internal data class SingboxDnsSelection(
    val presetId: String = "cf",
    val onPresetSelected: (String) -> Unit = {},
)

@Composable
internal fun SingboxProfileSettingsScreen(
    modifier: Modifier = Modifier,
    scrollState: LazyListState = rememberLazyListState(),
    advanced: Boolean = false,
    navigation: SingboxNavigationActions = SingboxNavigationActions(),
    dns: SingboxDnsSelection = SingboxDnsSelection(),
    importInputs: SingboxImportInputs,
    connectionSnapshot: SingboxDesktopConnection.Snapshot,
    subscriptionState: SingboxSubscriptionState = SingboxSubscriptionState(),
    subscriptionActions: SingboxSubscriptionActions = SingboxSubscriptionActions(),
    selection: SingboxSubscriptionSelection = SingboxSubscriptionSelection(),
    onSelectImportedProfile: (SingboxDesktopProfile) -> Unit = {},
    onImport: () -> Boolean,
    onSaveSelection: () -> Unit,
    isCurrentImportedProfile: (SingboxDesktopProfile) -> Boolean = { true },
) {
    val access = SingboxSettingsAccess.from(connectionSnapshot, subscriptionState)
    val dialogs = remember { DesktopSingboxDialogsState() }
    val inputs = DesktopSingboxMainInputs(importInputs, subscriptionState, selection, access)
    val actions = DesktopSingboxMainActions(
        subscriptionActions, onSelectImportedProfile, onImport, onSaveSelection, isCurrentImportedProfile,
    )
    val dialogOpen =
        dialogs.profileDialog || dialogs.detailsId != null || dialogs.editor.showDialog || dialogs.statusDialog
    val snackbar = rememberDesktopSingboxSnackbar(
        importInputs.preferencesError,
        subscriptionState.subscriptionError,
        dialogOpen,
        importInputs.preferencesErrorEvent,
    )
    if (advanced) {
        val missingPin = selection.pinnedProfileId?.takeIf { id ->
            subscriptionState.subscriptions.none { group -> group.profiles.any { it.id == id } }
        }
        SingboxAdvancedScreen(
            modifier = modifier,
            state = desktopSingboxAdvancedState(importInputs, subscriptionState, selection, access, dns, missingPin),
            labels = desktopSingboxAdvancedLabels(),
            extraDialogs = { DesktopSingboxDialogs(dialogs, inputs, actions) },
            snackbarHostState = snackbar,
            onMenuAction = { action ->
                when (action) {
                    "profile" -> dialogs.profileDialog = true
                    "status" -> dialogs.statusDialog = true
                    "unpin" -> if (access.canSelectAutomatic && missingPin != null) {
                        selection.onUnpinMissingProfile(missingPin)
                    }
                }
            },
            onBack = navigation.onAdvancedBack,
            onSort = selection.onSubscriptionProfileSortChanged,
            onDns = dns.onPresetSelected,
            onTimeout = subscriptionActions.onProbeTimeout,
            onPing = { subscriptionActions.onProbe(null) },
            onRefresh = subscriptionActions.onRefreshAllSubscriptions,
            onRestore = {
                if (access.canEditSubscriptions) {
                    DesktopSingboxPresets.missing(subscriptionState.subscriptions, DesktopSingboxPresets.groups)
                        .forEach { subscriptionActions.onRestoreSubscription(it) }
                }
            },
        )
        return
    }
    DesktopSingboxMain(
        modifier = modifier,
        scrollState = scrollState,
        inputs = inputs,
        actions = actions,
        onBack = navigation.onBack,
        onOpenAdvanced = navigation.onOpenAdvanced,
        dialogs = dialogs,
        extraDialogs = { DesktopSingboxDialogs(dialogs, inputs, actions) },
        snackbarHostState = snackbar,
    )
}

@Composable
private fun desktopSingboxAdvancedState(
    imports: SingboxImportInputs,
    state: SingboxSubscriptionState,
    selection: SingboxSubscriptionSelection,
    access: SingboxSettingsAccess,
    dns: SingboxDnsSelection,
    missingPin: String?,
): SingboxAdvancedState = SingboxAdvancedState(
    sortByName = selection.sortSubscriptionProfilesByName,
    dnsPresetId = dns.presetId,
    dnsOptions = DnsPresets.ALL.map { it.id to it.name },
    timeoutSeconds = state.probe.timeoutSeconds,
    canEdit = access.choicesAvailable && access.storeAvailable,
    canRestore = access.canProbe,
    canPing = access.canProbe && state.subscriptions.isNotEmpty(),
    canRefresh = access.canEditSubscriptions && state.subscriptions.any { !it.local },
    commitTimeoutOnRelease = true,
    menuActions = desktopSingboxAdvancedMenu(imports, state, selection, access, missingPin),
)

@Composable
private fun desktopSingboxAdvancedMenu(
    imports: SingboxImportInputs,
    state: SingboxSubscriptionState,
    selection: SingboxSubscriptionSelection,
    access: SingboxSettingsAccess,
    missingPin: String?,
): List<SingboxMainMenuAction> {
    val chainNeedsPrimary = selection.selectedSubscriptionProfileId == null &&
        (state.subscriptions.any { it.profiles.isNotEmpty() } || selection.chainProfileIds.isNotEmpty())
    val hasRefreshStatus = state.refreshingSubscriptionId in
        setOf(ALL_SUBSCRIPTIONS_REFRESH_ID, AUTO_SUBSCRIPTIONS_REFRESH_ID)
    val hasStatusError = listOf(
        state.subscriptionError, state.backgroundRefreshError, state.probe.error, state.tunStatusKey,
    ).any { it != null }
    val hasStatus = (selection.automaticSelected && selection.automaticUnavailable) ||
        hasRefreshStatus ||
        chainNeedsPrimary ||
        selection.chainProfileIds.size >= MAX_SINGBOX_CHAIN_PROFILES ||
        hasStatusError
    return listOfNotNull(
        if (imports.hasLocalProfile || imports.importError != null || imports.preferencesError != null) {
            SingboxMainMenuAction("profile", desktopString("desktop_singbox_local_profile"))
        } else {
            null
        },
        if (hasStatus) SingboxMainMenuAction("status", desktopString("desktop_singbox_status")) else null,
        missingPin?.let {
            SingboxMainMenuAction("unpin", desktopString("saved_strategy_unpin"), access.canSelectAutomatic)
        },
    )
}

@Composable
private fun desktopSingboxAdvancedLabels(): SingboxAdvancedLabels {
    return SingboxAdvancedLabels(
        title = desktopString("singbox_advanced_title"),
        sort = desktopString("singbox_sort_section"),
        latency = desktopString("singbox_sort_by_latency"),
        name = desktopString("singbox_sort_by_name"),
        dns = desktopString("singbox_dns_section"),
        dnsSummary = desktopString("singbox_dns_summary"),
        timeout = desktopString("singbox_probe_timeout_label"),
        timeoutValue = { desktopString("singbox_probe_timeout_value", it) },
        timeoutHint = desktopString("singbox_probe_timeout_hint"),
        actions = desktopString("singbox_actions_section"),
        ping = desktopString("singbox_ping_all_button"),
        refresh = desktopString("singbox_refresh_all_button"),
        subscriptions = desktopString("singbox_subscriptions_section"),
        restoreHint = desktopString("singbox_restore_defaults_hint"),
        restore = desktopString("singbox_restore_defaults_button"),
        restoreTitle = desktopString("singbox_restore_defaults_title"),
        restoreConfirm = desktopString("singbox_restore_defaults_confirm"),
        cancel = desktopString("singbox_cancel"),
    )
}

@Composable
private fun DesktopSingboxDialogs(
    dialogs: DesktopSingboxDialogsState,
    inputs: DesktopSingboxMainInputs,
    actions: DesktopSingboxMainActions,
) {
    val editor = dialogs.editor
    val state = inputs.subscriptions
    val access = inputs.access
    val groups = state.subscriptions.sortedBy(DesktopSubscriptionGroup::userOrder)
    DesktopSingboxProfileDialog(dialogs, inputs, actions)
    DesktopSingboxStatusDialog(dialogs, inputs)
    SingboxEditorDialog(editor, state, actions.subscriptions, access)
    dialogs.detailsId?.let { id ->
        groups.firstOrNull { it.id == id }?.let { group ->
            AlertDialog(
                modifier = LocalSingboxDialogPresentation.current.modifier,
                properties = LocalSingboxDialogPresentation.current.properties,
                onDismissRequest = { dialogs.detailsId = null },
                title = { Text(group.name) },
                text = {
                    Column {
                        SubscriptionDetails(group, access.canEditSubscriptions, editor, actions.subscriptions)
                        state.subscriptionError?.let { ProfileMessageCard(it) }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { dialogs.detailsId = null }) { Text(desktopString("singbox_cancel")) }
                },
            )
        }
    }
    SubscriptionDialogs(editor, groups, access.canEditSubscriptions, actions.subscriptions)
}

@Composable
private fun DesktopSingboxProfileDialog(
    dialogs: DesktopSingboxDialogsState,
    inputs: DesktopSingboxMainInputs,
    actions: DesktopSingboxMainActions,
) {
    val selection = inputs.selection
    val state = inputs.subscriptions
    val access = inputs.access
    if (dialogs.profileDialog) {
        var unavailableProfile by remember(inputs.importInputs.profile?.sourceJson) { mutableStateOf(false) }
        AlertDialog(
            modifier = LocalSingboxDialogPresentation.current.modifier,
            properties = LocalSingboxDialogPresentation.current.properties,
            onDismissRequest = { dialogs.profileDialog = false },
            title = { Text(desktopString("desktop_singbox_local_profile")) },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    inputs.importInputs.importError?.let { ProfileMessageCard(it) }
                    inputs.importInputs.preferencesError?.let { ProfileMessageCard(it) }
                    val profile = inputs.importInputs.profile
                    val profileId = inputs.importInputs.profileId
                    if (unavailableProfile) {
                        Text(desktopString("desktop_singbox_local_unavailable"))
                    }
                    if (profile != null && profileId != null) {
                        SingboxProfileSummary(
                            profile, inputs.importInputs.savedProfileId == profileId,
                            onSaveSelection = {
                                if (actions.isCurrentImportedProfile(profile)) {
                                    actions.saveSelection()
                                } else {
                                    unavailableProfile = true
                                }
                            },
                            canSave = access.canImport,
                            isCurrent = actions.isCurrentImportedProfile,
                        )
                    } else if (isMissingSelectedProfile(selection, inputs.importInputs.savedProfileId, state)) {
                        ProfileMessageCard(
                            desktopString("desktop_singbox_selected_unavailable"),
                        )
                    } else {
                        Text(desktopString("desktop_singbox_local_unavailable"))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { dialogs.profileDialog = false }) { Text(desktopString("singbox_cancel")) }
            },
        )
    }
}

@Composable
private fun DesktopSingboxStatusDialog(
    dialogs: DesktopSingboxDialogsState,
    inputs: DesktopSingboxMainInputs,
) {
    val state = inputs.subscriptions
    val selection = inputs.selection
    if (dialogs.statusDialog) {
        val profiles = state.subscriptions.flatMap { it.profiles }
        AlertDialog(
            modifier = LocalSingboxDialogPresentation.current.modifier,
            properties = LocalSingboxDialogPresentation.current.properties,
            onDismissRequest = { dialogs.statusDialog = false },
            title = { Text(desktopString("desktop_singbox_status")) },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    if (selection.automaticSelected && selection.automaticUnavailable) {
                        Text(desktopString("desktop_singbox_auto_unavailable"))
                    }
                    when (state.refreshingSubscriptionId) {
                        ALL_SUBSCRIPTIONS_REFRESH_ID -> ProfileMessageCard(
                            desktopString("desktop_singbox_refresh_all"),
                        )
                        AUTO_SUBSCRIPTIONS_REFRESH_ID -> ProfileMessageCard(
                            desktopString("desktop_singbox_refresh_auto"),
                        )
                    }
                    if (selection.selectedSubscriptionProfileId == null &&
                        (profiles.isNotEmpty() || selection.chainProfileIds.isNotEmpty())
                    ) {
                        Text(
                            desktopString("desktop_singbox_chain_primary"),
                        )
                    }
                    if (selection.chainProfileIds.size >= MAX_SINGBOX_CHAIN_PROFILES) {
                        Text(
                            desktopString("desktop_singbox_chain_limit", MAX_SINGBOX_CHAIN_PROFILES),
                        )
                    }
                    state.subscriptionError?.let { ProfileMessageCard(it) }
                    state.backgroundRefreshError?.let { ProfileMessageCard(it) }
                    state.probe.error?.let { ProfileMessageCard(it) }
                    state.tunStatusKey?.let { Text(desktopString(it)) }
                }
            },
            confirmButton = {
                TextButton(onClick = { dialogs.statusDialog = false }) { Text(desktopString("singbox_cancel")) }
            },
        )
    }
}

@Composable
internal fun SingboxEditorDialog(
    editor: SubscriptionEditor,
    subscriptionState: SingboxSubscriptionState,
    subscriptionActions: SingboxSubscriptionActions,
    access: SingboxSettingsAccess,
) {
    if (editor.showDialog) {
        val source = editor.editingSource
        val sourceUnchanged = source?.let { original ->
            subscriptionState.subscriptions.any {
                it.id == original.id && it.name == original.name && it.url == original.url
            }
        } ?: true
        SingboxSubscriptionEditorDialog(
            name = editor.name,
            url = editor.url,
            labels = SingboxSubscriptionFieldLabels(
                name = desktopString("singbox_group_name_hint"),
                url = desktopString("singbox_group_url_hint"),
                namePlaceholder = desktopString("singbox_group_name_auto_hint"),
            ),
            title = desktopString("singbox_add_group_title"),
            confirmLabel = if (source == null) {
                desktopString("singbox_add_group_button")
            } else {
                desktopString("desktop_singbox_save_subscription")
            },
            cancelLabel = desktopString("singbox_cancel"),
            error = if (sourceUnchanged) {
                if (source == null) subscriptionState.addSubscriptionError else subscriptionState.subscriptionError
            } else {
                desktopString("desktop_singbox_source_changed")
            },
            onNameChanged = {
                editor.invalidateAttempt()
                editor.name = it.take(128)
                if (source == null) subscriptionActions.onClearAddSubscriptionError()
            },
            onUrlChanged = {
                editor.invalidateAttempt()
                editor.url = it.take(4096)
                if (source == null) subscriptionActions.onClearAddSubscriptionError()
            },
            onConfirm = {
                confirmSubscriptionEditor(editor, source, subscriptionActions)
            },
            onDismiss = {
                editor.invalidateAttempt()
                editor.showDialog = false
                if (source == null) subscriptionActions.onClearAddSubscriptionError()
            },
            confirmEnabled = canConfirmSubscriptionEditor(access, source, sourceUnchanged, editor),
            nameEnabled = access.canEditSubscriptions,
            urlEnabled = access.canEditSubscriptions && source?.local != true,
            dismissEnabled = access.canEditSubscriptions,
        )
    }
}

private fun confirmSubscriptionEditor(
    editor: SubscriptionEditor,
    source: DesktopSubscriptionGroup?,
    actions: SingboxSubscriptionActions,
) {
    if (source == null && ru.ozero.enginescore.settings.isCyberportalCatalogImport(editor.url.trim())) {
        val attempt = editor.nextAttempt()
        actions.onImportCyberportalCatalog(
            { editor.isCurrentAttempt(attempt) },
            { if (editor.isCurrentAttempt(attempt)) editor.showDialog = false },
        )
        return
    }
    val committed = if (source == null) {
        actions.onAddSubscription(editor.name.trim(), editor.url.trim())
    } else {
        actions.onEditSubscription(source.id, editor.name.trim(), editor.url.trim())
    }
    if (committed) editor.showDialog = false
}

private fun canConfirmSubscriptionEditor(
    access: SingboxSettingsAccess,
    source: DesktopSubscriptionGroup?,
    sourceUnchanged: Boolean,
    editor: SubscriptionEditor,
): Boolean = access.canEditSubscriptions &&
    sourceUnchanged &&
    (source == null || (editor.name.isNotBlank() && (source.local || editor.url.isNotBlank())))

internal data class SingboxImportInputs(
    val profile: SingboxDesktopProfile?,
    val profileId: String?,
    val savedProfileId: String?,
    val importError: String?,
    val preferencesError: String?,
    val hasLocalProfile: Boolean = profile != null,
    val preferencesErrorEvent: Long = 0L,
)

internal fun isMissingSelectedProfile(
    selection: SingboxSubscriptionSelection,
    savedProfileId: String?,
    subscriptionState: SingboxSubscriptionState,
): Boolean {
    val hasSelection = savedProfileId != null || selection.selectedSubscriptionProfileId != null
    return !selection.automaticSelected &&
        hasSelection &&
        subscriptionState.subscriptions.none { group ->
            group.profiles.any { it.id == selection.selectedSubscriptionProfileId }
        }
}

internal const val DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG = "desktop-singbox-settings-scroll"
internal const val DESKTOP_SUBSCRIPTIONS_HEADER_TEST_TAG = "desktop-subscriptions-header"
internal const val DESKTOP_SUBSCRIPTION_GROUP_TEST_TAG_PREFIX = "desktop-subscription-group-"
internal const val DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX = "desktop-subscription-profile-"
internal const val DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX = "desktop-subscription-remove-"

internal class SubscriptionEditor {
    private var attempt = 0L
    fun nextAttempt(): Long = ++attempt
    fun invalidateAttempt() {
        attempt++
    }
    fun isCurrentAttempt(value: Long): Boolean = showDialog && attempt == value
    var name by mutableStateOf("")
    var url by mutableStateOf("")
    var editingSource by mutableStateOf<DesktopSubscriptionGroup?>(null)
    var showDialog by mutableStateOf(false)
    var pendingRemoveId by mutableStateOf<String?>(null)
    var pendingInsecureRetry by mutableStateOf<DesktopSubscriptionGroup?>(null)
}

@Composable
internal fun desktopSubscriptionStatus(group: DesktopSubscriptionGroup): String {
    val updated = group.lastUpdated.takeIf { it > 0 }?.let {
        java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
            .format(java.util.Date(it))
    }
    val error = group.lastRefreshErrorCode?.let { subscriptionErrorLabel(it) }
    return when {
        error != null && updated != null -> desktopString(
            "singbox_group_status_error_after_update", updated, group.serverCount, error,
        )
        error != null -> desktopString("singbox_group_status_error", error)
        updated != null -> desktopString("singbox_group_status_updated", updated, group.serverCount)
        else -> desktopString("singbox_group_status_never")
    }
}

@Composable
internal fun SubscriptionDetails(
    group: DesktopSubscriptionGroup,
    enabled: Boolean,
    editor: SubscriptionEditor,
    actions: SingboxSubscriptionActions,
) {
    val language = LocalDesktopLanguageTag.current
    subscriptionMetadataBeforeWarning(group, language).forEach { label ->
        Text(label, style = MaterialTheme.typography.labelSmall, color = OzeroDesktopPalette.Text2)
    }
    if (group.lastUpdated > 0 && group.lastRefreshErrorCode != null) {
        ProfileMessageCard(
            desktopString("desktop_subscription_cached_warning"),
        )
    }
    subscriptionMetadataAfterWarning(group, language).forEach { label ->
        Text(label, style = MaterialTheme.typography.labelSmall, color = OzeroDesktopPalette.Text2)
    }
    group.lastRefreshErrorCode?.let { code ->
        ProfileMessageCard(subscriptionErrorLabel(code))
        if (code == "tls_certificate" && !group.allowInsecureTls) {
            TextButton(
                onClick = { editor.pendingInsecureRetry = group },
                enabled = enabled,
                colors = desktopSurfaceTextButtonColors(),
            ) {
                Text(desktopString("desktop_subscription_tls_retry"))
            }
        }
    }
    if (group.allowInsecureTls) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                desktopString("desktop_subscription_tls_disabled"),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            Switch(
                checked = true,
                onCheckedChange = { checked -> if (!checked) actions.onDisableInsecureTls(group.id) },
                enabled = enabled,
            )
        }
    }
}

private fun subscriptionMetadataBeforeWarning(group: DesktopSubscriptionGroup, language: String): List<String> =
    buildList {
        add(
            if (group.local) {
                DesktopStrings.get("desktop_singbox_local_group", language)
            } else {
                subscriptionHost(group.url, DesktopStrings.get("desktop_subscription_source", language))
            },
        )
        val listLimit = if (group.serverCount > group.profiles.size) {
            " " + DesktopStrings.get("desktop_subscription_list_limit", language)
        } else {
            ""
        }
        add(
            DesktopStrings.get("desktop_subscription_server_count", language, group.profiles.size) +
                listLimit + subscriptionQuotaLabel(group, language),
        )
        if (group.lastUpdated > 0) {
            add(
                DesktopStrings.get("desktop_subscription_updated", language) + ": " +
                    DesktopLogTimestampFormatter.format(Instant.ofEpochMilli(group.lastUpdated)),
            )
        }
    }

private fun subscriptionMetadataAfterWarning(group: DesktopSubscriptionGroup, language: String): List<String> =
    buildList {
        if (group.lastAttemptAt > 0) {
            val resultKey = if (group.lastRefreshErrorCode == null) {
                "desktop_subscription_attempt_success"
            } else {
                "desktop_subscription_attempt_failure"
            }
            add(
                DesktopStrings.get("desktop_subscription_last_check", language) + ": " +
                    DesktopLogTimestampFormatter.format(Instant.ofEpochMilli(group.lastAttemptAt)) +
                    " · " + DesktopStrings.get(resultKey, language),
            )
        }
        if (group.expiryDate > 0) {
            add(
                if (group.expiryDate <= Instant.MAX.epochSecond) {
                    DesktopStrings.get("desktop_subscription_expiry", language) + ": " +
                        DesktopLogTimestampFormatter.format(Instant.ofEpochSecond(group.expiryDate))
                } else {
                    DesktopStrings.get("desktop_subscription_no_expiry", language)
                },
            )
        }
    }

@Composable
internal fun SubscriptionDialogs(
    editor: SubscriptionEditor,
    subscriptions: List<DesktopSubscriptionGroup>,
    enabled: Boolean,
    actions: SingboxSubscriptionActions,
) {
    editor.pendingRemoveId?.let { id ->
        val group = subscriptions.firstOrNull { it.id == id }
        SingboxConfirmDialog(
            title = desktopString("singbox_group_delete_confirm_title"),
            message = if (group == null) {
                desktopString("desktop_action_subscription_source_unavailable")
            } else {
                desktopString("desktop_singbox_delete_source", group.name)
            },
            confirmLabel = desktopString("singbox_group_delete"),
            cancelLabel = desktopString("singbox_cancel"),
            onConfirm = {
                if (enabled && group != null) actions.onRemoveSubscription(id)
                editor.pendingRemoveId = null
            },
            onDismiss = { editor.pendingRemoveId = null },
            confirmEnabled = enabled && group != null,
        )
    }
    editor.pendingInsecureRetry?.let { source ->
        // A refresh or restore can replace the source under the same ID while the dialog is open.
        val canRetry = enabled && source in subscriptions
        SingboxConfirmDialog(
            title = desktopString("desktop_singbox_tls_title"),
            message = desktopString("desktop_singbox_tls_warning"),
            confirmLabel = desktopString("desktop_singbox_tls_confirm"),
            cancelLabel = desktopString("singbox_cancel"),
            onConfirm = {
                actions.onAllowInsecureTlsRetry(source)
                editor.pendingInsecureRetry = null
            },
            onDismiss = { editor.pendingInsecureRetry = null },
            confirmEnabled = canRetry,
        )
    }
}

internal const val ALL_SUBSCRIPTIONS_REFRESH_ID = "__all_subscriptions__"
internal const val AUTO_SUBSCRIPTIONS_REFRESH_ID = "__auto_subscriptions__"

private fun subscriptionHost(url: String, fallback: String): String = runCatching {
    url.toHttpUrl().host
}.getOrDefault(fallback)

private fun subscriptionQuotaLabel(group: DesktopSubscriptionGroup, language: String): String = when {
    group.bytesRemaining > 0L ->
        " · " + DesktopStrings.get("desktop_subscription_quota_left", language, group.bytesRemaining / (1024 * 1024))
    group.bytesUsed > 0L ->
        " · " + DesktopStrings.get("desktop_subscription_quota_used", language, group.bytesUsed / (1024 * 1024))
    else -> ""
}

@Composable
internal fun subscriptionErrorLabel(code: String): String =
    desktopSubscriptionErrorText(code, LocalDesktopLanguageTag.current)

internal fun desktopSubscriptionRefreshError(code: String, language: String): String =
    DesktopStrings.get("singbox_refresh_error", language, desktopSubscriptionErrorText(code, language))

internal fun desktopSubscriptionErrorText(code: String, language: String): String {
    val safeCode = when (code) {
        "tls_certificate", "dns", "timeout", "http", "no_profiles", "body_too_large", "invalid_url", "network" -> code
        else -> "unknown"
    }
    return DesktopStrings.get("singbox_refresh_error_$safeCode", language)
}

@Composable
internal fun ProfileMessageCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
    }
}
