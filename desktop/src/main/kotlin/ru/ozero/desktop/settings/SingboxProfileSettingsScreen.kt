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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import ru.ozero.app.ui.settings.engines.SingboxConfirmDialog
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
    val anotherSessionActive: Boolean = false,
    val probe: SingboxProbePresentation = SingboxProbePresentation(),
    val tunStatusKey: String? = null,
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
    val onAddSubscription: (String, String) -> Boolean = { _, _ -> false },
    val onEditSubscription: (String, String, String) -> Boolean = { _, _, _ -> false },
    val onRefreshSubscription: (String) -> Unit = {},
    val onRefreshAllSubscriptions: () -> Unit = {},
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
    val selectedSubscriptionProfileId: String? = null,
    val chainProfileIds: List<String> = emptyList(),
    val onChainProfileToggle: (String, Boolean) -> Unit = { _, _ -> },
    val onMoveChainProfile: (String, Int) -> Unit = { _, _ -> },
    val onRemoveMissingChainProfile: (String) -> Unit = {},
    val sortSubscriptionProfilesByName: Boolean = false,
    val onSubscriptionProfileSortChanged: (Boolean) -> Unit = {},
    val onSelectSubscriptionProfile: (DesktopSubscriptionProfile) -> Unit = {},
    val automaticSelected: Boolean = false,
    val automaticUnavailable: Boolean = false,
    val onSelectAutomatic: () -> Unit = {},
)

internal data class SingboxSettingsAccess(
    val sessionIdle: Boolean,
    val refreshingId: String?,
    val storeAvailable: Boolean,
) {
    val canImport: Boolean get() = sessionIdle && refreshingId == null
    val canSelectAutomatic: Boolean get() = sessionIdle && storeAvailable
    val canEditSubscriptions: Boolean get() = canImport && storeAvailable

    fun canSelectCached(groupId: String): Boolean =
        sessionIdle && storeAvailable && refreshingId != groupId

    companion object {
        fun from(snapshot: SingboxDesktopConnection.Snapshot, state: SingboxSubscriptionState): SingboxSettingsAccess =
            SingboxSettingsAccess(
                !state.anotherSessionActive &&
                    snapshot.state == DesktopVpnController.State.STOPPED &&
                    !snapshot.operationPending &&
                    !snapshot.disconnecting,
                state.refreshingSubscriptionId,
                state.subscriptionStoreAvailable,
            )
    }
}

internal fun canToggleChainProfile(
    profileId: String,
    selectedProfileId: String?,
    chainOrder: Int,
    chainFull: Boolean,
    enabled: Boolean,
): Boolean = enabled && selectedProfileId != null && profileId != selectedProfileId && (chainOrder >= 0 || !chainFull)

internal class DesktopSingboxDialogsState {
    val editor = SubscriptionEditor()
    val shareEditor = ShareLinkEditor()
    var manualDialog by mutableStateOf(false)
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
    onImport: () -> Unit,
    onSaveSelection: () -> Unit,
    isCurrentImportedProfile: (SingboxDesktopProfile) -> Boolean = { true },
) {
    val access = SingboxSettingsAccess.from(connectionSnapshot, subscriptionState)
    if (advanced) {
        SingboxAdvancedScreen(
            modifier = modifier,
            state = SingboxAdvancedState(
                sortByName = selection.sortSubscriptionProfilesByName,
                dnsPresetId = dns.presetId,
                dnsOptions = DnsPresets.ALL.map { it.id to it.name },
                timeoutSeconds = subscriptionState.probe.timeoutSeconds,
                canEdit = access.canEditSubscriptions,
                canPing = access.canEditSubscriptions && subscriptionState.subscriptions.isNotEmpty(),
                canRefresh = access.canEditSubscriptions && subscriptionState.subscriptions.any { !it.local },
                probeRunning = subscriptionState.probe.running,
                probeCleanupPending = subscriptionState.probe.cleanupPending,
                probeTotal = subscriptionState.probe.total,
                probePending = subscriptionState.probe.pending.size,
                probeError = subscriptionState.probe.error,
                canStopProbe = true,
                commitTimeoutOnRelease = true,
            ),
            labels = SingboxAdvancedLabels(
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
                stop = desktopSingboxText("Отменить тест", "Cancel test"),
                retryStop = desktopSingboxText("Повторить остановку", "Retry stopping"),
            ),
            onBack = navigation.onAdvancedBack,
            onSort = selection.onSubscriptionProfileSortChanged,
            onDns = dns.onPresetSelected,
            onTimeout = subscriptionActions.onProbeTimeout,
            onPing = { subscriptionActions.onProbe(null) },
            onStopProbe = subscriptionActions.onStopProbe,
            onRefresh = subscriptionActions.onRefreshAllSubscriptions,
            onRestore = {
                if (access.canEditSubscriptions) {
                    DesktopSingboxPresets.missing(subscriptionState.subscriptions, DesktopSingboxPresets.groups)
                        .forEach { subscriptionActions.onAddSubscription(it.name, it.url) }
                }
            },
        )
        return
    }
    val dialogs = remember { DesktopSingboxDialogsState() }
    val inputs = DesktopSingboxMainInputs(importInputs, subscriptionState, selection, access)
    val actions = DesktopSingboxMainActions(
        subscriptionActions, onSelectImportedProfile, onImport, onSaveSelection, isCurrentImportedProfile,
    )
    DesktopSingboxMain(
        modifier = modifier,
        scrollState = scrollState,
        inputs = inputs,
        actions = actions,
        onBack = navigation.onBack,
        onOpenAdvanced = navigation.onOpenAdvanced,
        dialogs = dialogs,
        extraDialogs = {
            DesktopSingboxDialogs(dialogs, inputs, actions)
        },
    )
}

@Composable
private fun DesktopSingboxDialogs(
    dialogs: DesktopSingboxDialogsState,
    inputs: DesktopSingboxMainInputs,
    actions: DesktopSingboxMainActions,
) {
    val editor = dialogs.editor
    val shareEditor = dialogs.shareEditor
    val state = inputs.subscriptions
    val access = inputs.access
    val groups = state.subscriptions.sortedBy(DesktopSubscriptionGroup::userOrder)
    DesktopSingboxProfileDialog(dialogs, inputs, actions)
    DesktopSingboxStatusDialog(dialogs, inputs)
    SingboxEditorDialog(editor, state, actions.subscriptions, access)
    if (dialogs.manualDialog) {
        AlertDialog(
            onDismissRequest = { dialogs.manualDialog = false },
            title = { Text(desktopSingboxText("Ссылки серверов", "Server links")) },
            text = {
                DesktopSingboxShareLinkImportSection(shareEditor, access.canImport) {
                    actions.selectImported(it)
                    dialogs.manualDialog = false
                    dialogs.profileDialog = true
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { dialogs.manualDialog = false }) { Text(desktopString("singbox_cancel")) }
            },
        )
    }
    dialogs.detailsId?.let { id ->
        groups.firstOrNull { it.id == id }?.let { group ->
            AlertDialog(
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
            onDismissRequest = { dialogs.profileDialog = false },
            title = { Text(desktopSingboxText("Локальный профиль", "Local profile")) },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    inputs.importInputs.importError?.let { ProfileMessageCard(it) }
                    inputs.importInputs.preferencesError?.let { ProfileMessageCard(it) }
                    val profile = inputs.importInputs.profile
                    val profileId = inputs.importInputs.profileId
                    if (unavailableProfile) {
                        Text(desktopSingboxText("Локальный профиль недоступен.", "The local profile is unavailable."))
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
                            desktopSingboxText(
                                "Ранее выбранный профиль sing-box недоступен. " +
                                    "Импортируйте JSON или выберите сервер подписки.",
                                "The previously selected sing-box profile is unavailable. " +
                                    "Import JSON or select a server.",
                            ),
                        )
                    } else {
                        Text(desktopSingboxText("Локальный профиль недоступен.", "The local profile is unavailable."))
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
    val profiles = state.subscriptions.sortedBy(DesktopSubscriptionGroup::userOrder)
        .flatMap { it.profiles }.associateBy { it.id }
    if (dialogs.statusDialog) {
        AlertDialog(
            onDismissRequest = { dialogs.statusDialog = false },
            title = { Text(desktopSingboxText("Состояние", "Status")) },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    if (selection.automaticSelected && selection.automaticUnavailable) {
                        Text(desktopString("desktop_singbox_auto_unavailable"))
                    }
                    when (state.refreshingSubscriptionId) {
                        ALL_SUBSCRIPTIONS_REFRESH_ID -> ProfileMessageCard(
                            desktopSingboxText("Обновляются все подписки…", "Refreshing all subscriptions…"),
                        )
                        AUTO_SUBSCRIPTIONS_REFRESH_ID -> ProfileMessageCard(
                            desktopSingboxText(
                                "Выполняется автообновление подписок…", "Automatically refreshing subscriptions…",
                            ),
                        )
                    }
                    if (selection.selectedSubscriptionProfileId == null &&
                        (profiles.isNotEmpty() || selection.chainProfileIds.isNotEmpty())
                    ) {
                        Text(
                            desktopSingboxText(
                                "Для цепочки сначала выберите основной профиль из подписки.",
                                "Select a primary subscription profile before configuring a chain.",
                            ),
                        )
                    }
                    if (selection.chainProfileIds.size >= MAX_SINGBOX_CHAIN_PROFILES) {
                        Text(
                            desktopSingboxText(
                                "Достигнут лимит: $MAX_SINGBOX_CHAIN_PROFILES узлов.",
                                "The limit of $MAX_SINGBOX_CHAIN_PROFILES nodes has been reached.",
                            ),
                        )
                    }
                    if (selection.chainProfileIds.any { it !in profiles }) {
                        val message = desktopSingboxText(
                            "В подписках больше нет части узлов. " +
                                "Обновите подписку или явно уберите их, чтобы изменить маршрут.",
                            "Some nodes are no longer in subscriptions. " +
                                "Refresh or remove them to change the route.",
                        )
                        Text(message)
                    }
                    state.subscriptionError?.let { ProfileMessageCard(it) }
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
                desktopSingboxText("Сохранить подписку", "Save subscription")
            },
            cancelLabel = desktopString("singbox_cancel"),
            error = if (sourceUnchanged) {
                subscriptionState.subscriptionError
            } else {
                desktopSingboxText(
                    "Подписка изменилась или удалена. Отмените изменение и откройте источник заново.",
                    "The subscription changed or was removed. Cancel editing and reopen it.",
                )
            },
            onNameChanged = { editor.name = it.take(128) },
            onUrlChanged = { editor.url = it.take(4096) },
            onConfirm = {
                val committed = if (source == null) {
                    subscriptionActions.onAddSubscription(editor.name.trim(), editor.url.trim())
                } else {
                    subscriptionActions.onEditSubscription(source.id, editor.name.trim(), editor.url.trim())
                }
                if (committed) {
                    editor.showDialog = false
                }
            },
            onDismiss = { editor.showDialog = false },
            confirmEnabled = access.canEditSubscriptions &&
                sourceUnchanged &&
                editor.name.isNotBlank() &&
                (source?.local == true || editor.url.isNotBlank()),
            nameEnabled = access.canEditSubscriptions,
            urlEnabled = access.canEditSubscriptions && source?.local != true,
            dismissEnabled = access.canEditSubscriptions,
        )
    }
}

internal data class SingboxImportInputs(
    val profile: SingboxDesktopProfile?,
    val profileId: String?,
    val savedProfileId: String?,
    val importError: String?,
    val preferencesError: String?,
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

internal class ShareLinkEditor {
    var text by mutableStateOf("")
    var profiles by mutableStateOf(emptyList<DesktopImportedSingboxProfile>())
    var skippedUnsupportedCount by mutableStateOf(0)
    var error by mutableStateOf<String?>(null)
}

@Composable
internal fun DesktopSingboxShareLinkImportSection(
    editor: ShareLinkEditor,
    enabled: Boolean,
    onSelectProfile: (SingboxDesktopProfile) -> Unit,
) = with(editor) {
    val languageTag = LocalDesktopLanguageTag.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            desktopSingboxText("Или вставьте ссылки серверов", "Or paste server links"),
            style = MaterialTheme.typography.titleMedium,
        )
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it.take(MAX_SHARE_IMPORT_CHARACTERS)
                profiles = emptyList()
                skippedUnsupportedCount = 0
                error = null
            },
            enabled = enabled,
            label = { Text(desktopSingboxText("Ссылки серверов", "Server links")) },
            minLines = 3,
            maxLines = 8,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                try {
                    val result = DesktopSingboxShareLinkImporter.parse(text)
                    profiles = result.profiles
                    skippedUnsupportedCount = result.skippedUnsupportedCount
                    text = ""
                    error = null
                } catch (failure: DesktopSingboxShareImportException) {
                    profiles = emptyList()
                    skippedUnsupportedCount = 0
                    error = singboxImportFailureMessage(failure, languageTag)
                }
            },
            enabled = enabled && text.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
        ) {
            Text(desktopSingboxText("Разобрать ссылки", "Parse links"))
        }
        error?.let { ProfileMessageCard(it) }
        if (skippedUnsupportedCount > 0) {
            ProfileMessageCard(
                desktopSingboxText(
                    "Пропущено серверов, не поддерживаемых desktop-версией sing-box: $skippedUnsupportedCount.",
                    "Servers unsupported by desktop sing-box were skipped: $skippedUnsupportedCount.",
                ),
            )
        }
        profiles.forEach { imported ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(imported.name, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        imported.profile.upstreamHosts.joinToString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = OzeroDesktopPalette.Text2,
                    )
                }
                TextButton(
                    onClick = {
                        onSelectProfile(imported.profile)
                        profiles = emptyList()
                    },
                    enabled = enabled,
                    colors = desktopSurfaceTextButtonColors(),
                ) {
                    Text(desktopSingboxText("Выбрать", "Select"))
                }
            }
        }
    }
}

private fun singboxImportFailureMessage(failure: DesktopSingboxShareImportException, languageTag: String): String {
    if (languageTag.startsWith("ru", ignoreCase = true)) return failure.message.orEmpty()
    val resource = when (failure.errorCode) {
        "empty" -> "singbox_manual_links_error_empty"
        "invalid" -> "singbox_manual_links_error_parse"
        "unsupported" -> "singbox_manual_links_error_unsupported"
        else -> null
    }
    if (resource != null) return DesktopStrings.get(resource, languageTag)
    return when (failure.errorCode) {
        "too_large" -> "The profile text is too large."
        "too_many" -> "At most 50 servers can be imported at once."
        "insecure_tls" -> "This link disables TLS certificate verification and was not imported."
        else -> "Could not import the server links."
    }
}

internal class SubscriptionEditor {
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
    Text(
        if (group.local) {
            desktopString("desktop_singbox_local_group")
        } else {
            subscriptionHost(group.url, desktopSingboxText("Источник подписки", "Subscription source"))
        },
        style = MaterialTheme.typography.labelSmall,
        color = OzeroDesktopPalette.Text2,
    )
    val listLimit = if (group.serverCount > group.profiles.size) {
        desktopSingboxText(" (лимит списка)", " (list limit)")
    } else {
        ""
    }
    Text(
        desktopSingboxText("Серверов: ${group.profiles.size}", "Servers: ${group.profiles.size}") +
            listLimit + subscriptionQuotaLabel(group),
        style = MaterialTheme.typography.labelSmall,
        color = OzeroDesktopPalette.Text2,
    )
    if (group.lastUpdated > 0) {
        Text(
            desktopSingboxText("Обновлено", "Updated") + ": " +
                DesktopLogTimestampFormatter.format(java.time.Instant.ofEpochMilli(group.lastUpdated)),
            style = MaterialTheme.typography.labelSmall,
            color = OzeroDesktopPalette.Text2,
        )
    }
    if (group.lastUpdated > 0 && group.lastRefreshErrorCode != null) {
        ProfileMessageCard(
            desktopSingboxText(
                "Показаны данные предыдущей загрузки: обновить серверы не удалось.",
                "Showing the previous data because the server refresh failed.",
            ),
        )
    }
    if (group.lastAttemptAt > 0) {
        val attemptResult = if (group.lastRefreshErrorCode == null) {
            desktopSingboxText("успешно", "successful")
        } else {
            desktopSingboxText("ошибка", "failed")
        }
        Text(
            desktopSingboxText("Последняя проверка", "Last check") + ": " +
                DesktopLogTimestampFormatter.format(java.time.Instant.ofEpochMilli(group.lastAttemptAt)) +
                " · $attemptResult",
            style = MaterialTheme.typography.labelSmall,
            color = OzeroDesktopPalette.Text2,
        )
    }
    if (group.expiryDate > 0) {
        // Some providers use large sentinel values for accounts without an expiry.
        // Keep the cached servers accessible even if this optional date is not representable.
        val expiry = if (group.expiryDate <= Instant.MAX.epochSecond) {
            desktopSingboxText("Подписка до", "Subscription expires") + ": " +
                DesktopLogTimestampFormatter.format(Instant.ofEpochSecond(group.expiryDate))
        } else {
            desktopSingboxText("Срок подписки не указан.", "Subscription expiry is not specified.")
        }
        Text(
            expiry,
            style = MaterialTheme.typography.labelSmall,
            color = OzeroDesktopPalette.Text2,
        )
    }
    group.lastRefreshErrorCode?.let { code ->
        ProfileMessageCard(subscriptionErrorLabel(code))
        if (code == "tls_certificate" && !group.allowInsecureTls) {
            TextButton(
                onClick = { editor.pendingInsecureRetry = group },
                enabled = enabled,
                colors = desktopSurfaceTextButtonColors(),
            ) {
                Text(desktopSingboxText("Повторить без проверки сертификата", "Retry without certificate verification"))
            }
        }
    }
    if (group.allowInsecureTls) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                desktopSingboxText("Не проверять сертификат TLS", "Do not verify the TLS certificate"),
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
                desktopSingboxText("Источник больше не доступен.", "The source is no longer available.")
            } else {
                desktopSingboxText(
                    "Будут удалены источник «${group.name}» и его сохранённые серверы.",
                    "The source “${group.name}” and its saved servers will be removed.",
                )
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
            title = desktopSingboxText("Отключить проверку TLS?", "Disable TLS verification?"),
            message = desktopSingboxText(
                "Сертификат источника не прошёл проверку. Продолжайте только если доверяете этому URL. " +
                    "Трафик к серверу подписки может быть подменён.",
                "The source certificate could not be verified. Continue only if you trust this URL. " +
                    "Traffic to the subscription server could be intercepted.",
            ),
            confirmLabel = desktopSingboxText("Доверять и повторить", "Trust and retry"),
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

@Composable
private fun subscriptionQuotaLabel(group: DesktopSubscriptionGroup): String = when {
    group.bytesRemaining > 0L -> desktopSingboxText(
        " · осталось ${group.bytesRemaining / (1024 * 1024)} МБ", " · ${group.bytesRemaining / (1024 * 1024)} MB left",
    )
    group.bytesUsed > 0L -> desktopSingboxText(
        " · использовано ${group.bytesUsed / (1024 * 1024)} МБ", " · ${group.bytesUsed / (1024 * 1024)} MB used",
    )
    else -> ""
}

@Composable
internal fun subscriptionErrorLabel(code: String): String = when (code) {
    "tls_certificate" -> desktopSingboxText(
        "Не удалось проверить TLS-сертификат подписки.", "Could not verify the subscription TLS certificate.",
    )
    "timeout" -> desktopSingboxText("Истекло время ожидания ответа подписки.", "The subscription request timed out.")
    "dns" -> desktopSingboxText("Не удалось найти сервер подписки.", "The subscription server could not be found.")
    "http" -> desktopSingboxText(
        "Сервер подписки вернул ошибку HTTP.", "The subscription server returned an HTTP error.",
    )
    "no_profiles" -> desktopSingboxText("В подписке не найдены поддерживаемые серверы.", "No supported servers found.")
    "body_too_large" -> desktopSingboxText(
        "Ответ подписки превышает допустимый размер.", "Subscription response is too large.",
    )
    "invalid_url" -> desktopSingboxText("URL подписки некорректен.", "The subscription URL is invalid.")
    else -> desktopSingboxText("Не удалось обновить подписку.", "Could not refresh the subscription.")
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

private const val MAX_SHARE_IMPORT_CHARACTERS = 256 * 1024
