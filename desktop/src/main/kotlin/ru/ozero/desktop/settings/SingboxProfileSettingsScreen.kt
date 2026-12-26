package ru.ozero.desktop.settings

import java.io.File
import java.time.Instant
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import okhttp3.HttpUrl.Companion.toHttpUrl
import ru.ozero.app.ui.settings.engines.SingboxAutoSelectionRow
import ru.ozero.app.ui.settings.engines.SingboxChainHeading
import ru.ozero.app.ui.settings.engines.SingboxChainStepPresentation
import ru.ozero.app.ui.settings.engines.SingboxChainStepRow
import ru.ozero.app.ui.settings.engines.SingboxProfileSelectionRow
import ru.ozero.app.ui.settings.engines.SingboxConfirmDialog
import ru.ozero.app.ui.settings.engines.SingboxSubscriptionFieldLabels
import ru.ozero.app.ui.settings.engines.SingboxSubscriptionFields
import ru.ozero.app.ui.settings.engines.SingboxSubscriptionHeader
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.desktopSurfaceOutlinedButtonColors
import ru.ozero.desktop.desktopSurfaceTextButtonColors
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopServerProbeResult
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController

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
    val automaticCandidateCount: Int = 0,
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

@Composable
internal fun SingboxProfileSettingsScreen(
    modifier: Modifier = Modifier,
    scrollState: LazyListState = rememberLazyListState(),
    profile: SingboxDesktopProfile?,
    profileId: String?,
    savedProfileId: String?,
    importError: String?,
    preferencesError: String?,
    connectionSnapshot: SingboxDesktopConnection.Snapshot,
    subscriptionState: SingboxSubscriptionState = SingboxSubscriptionState(),
    subscriptionActions: SingboxSubscriptionActions = SingboxSubscriptionActions(),
    selection: SingboxSubscriptionSelection = SingboxSubscriptionSelection(),
    onSelectImportedProfile: (SingboxDesktopProfile) -> Unit = {},
    onImport: () -> Unit,
    onSaveSelection: () -> Unit,
) {
    val access = SingboxSettingsAccess.from(connectionSnapshot, subscriptionState)
    val canImport = access.canImport
    val editor = remember { SubscriptionEditor() }
    val shareEditor = remember { ShareLinkEditor() }
    val expandedSubscriptions = remember { mutableStateMapOf<String, Boolean>() }
    val importInputs = SingboxImportInputs(profile, profileId, savedProfileId, importError, preferencesError)
    val importActions = SingboxImportActions(onImport, onSaveSelection, onSelectImportedProfile)
    val importFirst = subscriptionState.subscriptions.isEmpty()

    LaunchedEffect(subscriptionState.subscriptionError) {
        if (subscriptionState.subscriptionError != null) scrollState.requestScrollToItem(0)
    }

    LazyColumn(
        modifier = modifier.fillMaxWidth().testTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG),
        state = scrollState,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item("auto-selection") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AutoSelectModeItem(selection, access.canSelectAutomatic)
                subscriptionState.subscriptionError?.let { ProfileMessageCard(it) }
                subscriptionState.tunStatusKey?.let { key ->
                    Text("TUN · ${desktopString(key)}", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        item("chain") {
            if (subscriptionState.subscriptions.any { it.profiles.isNotEmpty() } ||
                selection.chainProfileIds.isNotEmpty()
            ) {
                Column {
                    SingboxChainHeading(
                        title = desktopString("singbox_chain_title"),
                        summary = desktopString("singbox_chain_summary"),
                        empty = desktopString("singbox_chain_empty").takeIf { selection.chainProfileIds.isEmpty() },
                    )
                    if (subscriptionState.subscriptionStoreAvailable) {
                        ChainRecoveryControls(subscriptionState.subscriptions, selection, access.canEditSubscriptions)
                    }
                }
            }
        }
        if (importFirst) {
            singboxImportItem(importInputs, subscriptionState, selection, shareEditor, canImport, importActions)
        }
        subscriptionItems(
            editor = editor,
            state = subscriptionState,
            actions = subscriptionActions,
            selection = selection,
            enabled = access.canEditSubscriptions,
            canSelectCached = access::canSelectCached,
            expandedSubscriptions = expandedSubscriptions,
            onEditStarted = {
                val beforeEditor = subscriptionState.subscriptions.sumOf { group ->
                    1 + if (expandedSubscriptions[group.id] ?: true) group.profiles.size else 0
                }
                scrollState.requestScrollToItem(3 + beforeEditor + if (importFirst) 1 else 0)
            },
        )
        if (!importFirst) {
            singboxImportItem(importInputs, subscriptionState, selection, shareEditor, canImport, importActions)
        }
    }
    SubscriptionDialogs(editor, subscriptionState.subscriptions, access.canEditSubscriptions, subscriptionActions)
}

private data class SingboxImportInputs(
    val profile: SingboxDesktopProfile?,
    val profileId: String?,
    val savedProfileId: String?,
    val importError: String?,
    val preferencesError: String?,
)

private data class SingboxImportActions(
    val onImport: () -> Unit,
    val onSaveSelection: () -> Unit,
    val onSelectImportedProfile: (SingboxDesktopProfile) -> Unit,
)

private fun LazyListScope.singboxImportItem(
    inputs: SingboxImportInputs,
    subscriptionState: SingboxSubscriptionState,
    selection: SingboxSubscriptionSelection,
    shareEditor: ShareLinkEditor,
    canImport: Boolean,
    actions: SingboxImportActions,
) {
    val profile = inputs.profile
    val profileId = inputs.profileId
    val savedProfileId = inputs.savedProfileId
    val importError = inputs.importError
    val preferencesError = inputs.preferencesError
    val (onImport, onSaveSelection, onSelectImportedProfile) = actions
    item("profile") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = desktopSingboxText(
                    "Импортируйте JSON-профиль или добавьте подписку. При сохранении выбора локальный профиль " +
                        "и данные подписок записываются в приватные файлы пользователя.",
                    "Import a JSON profile or add a subscription. Saved profiles and subscription data " +
                        "are stored in private user files.",
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = OzeroDesktopPalette.Text2,
            )
            OutlinedButton(
                onClick = onImport,
                enabled = canImport,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = desktopSurfaceOutlinedButtonColors(),
                border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
            ) {
                Text(
                    if (profile == null) {
                        desktopSingboxText("Импортировать JSON-профиль", "Import JSON profile")
                    } else {
                        desktopSingboxText("Выбрать другой JSON-профиль", "Choose another JSON profile")
                    },
                )
            }

            DesktopSingboxShareLinkImportSection(
                editor = shareEditor,
                enabled = canImport,
                onSelectProfile = onSelectImportedProfile,
            )

            importError?.let { ProfileMessageCard(it) }
            preferencesError?.let { ProfileMessageCard(it) }
            if (profile != null && profileId != null) {
                SingboxProfileSummary(
                    profile = profile,
                    selectionSaved = savedProfileId == profileId,
                    subscriptionProfile = subscriptionState.subscriptions.any { group ->
                        group.profiles.any { it.profileJson == profile.sourceJson }
                    },
                    onSaveSelection = onSaveSelection,
                    canSave = canImport,
                )
            } else if (!selection.automaticSelected &&
                subscriptionState.subscriptions.none { group ->
                    group.profiles.any { it.id == selection.selectedSubscriptionProfileId }
                }
            ) {
                val message = if (savedProfileId != null || selection.selectedSubscriptionProfileId != null) {
                    desktopSingboxText(
                        "Ранее выбранный профиль sing-box недоступен. Импортируйте JSON или выберите сервер подписки.",
                        "The previously selected sing-box profile is unavailable. Import JSON or select a server.",
                    )
                } else {
                    desktopString("desktop_tun_input_requirement")
                }
                ProfileMessageCard(message)
            }

            HorizontalDivider()
        }
    }
}

internal const val DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG = "desktop-singbox-settings-scroll"
internal const val DESKTOP_SUBSCRIPTIONS_HEADER_TEST_TAG = "desktop-subscriptions-header"
internal const val DESKTOP_SUBSCRIPTION_GROUP_TEST_TAG_PREFIX = "desktop-subscription-group-"
internal const val DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX = "desktop-subscription-profile-"
internal const val DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX = "desktop-subscription-remove-"

private class ShareLinkEditor {
    var text by mutableStateOf("")
    var profiles by mutableStateOf(emptyList<DesktopImportedSingboxProfile>())
    var skippedUnsupportedCount by mutableStateOf(0)
    var error by mutableStateOf<String?>(null)
}

@Composable
private fun DesktopSingboxShareLinkImportSection(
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
        Text(
            desktopSingboxText(
                "Поддерживаются ссылки VLESS, VMess, Trojan и Shadowsocks. Можно вставить несколько строк.",
                "VLESS, VMess, Trojan and Shadowsocks links are supported. You can paste multiple lines.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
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

private class SubscriptionEditor {
    var name by mutableStateOf("")
    var url by mutableStateOf("")
    var editingSource by mutableStateOf<DesktopSubscriptionGroup?>(null)
    var pendingRemoveId by mutableStateOf<String?>(null)
    var pendingInsecureRetry by mutableStateOf<DesktopSubscriptionGroup?>(null)
}

@Composable
private fun AutoSelectModeItem(selection: SingboxSubscriptionSelection, enabled: Boolean) {
    SingboxAutoSelectionRow(
        selected = selection.automaticSelected,
        enabled = enabled,
        title = desktopString("singbox_auto_mode_title"),
        description = desktopString("singbox_auto_mode_desc"),
        modifier = Modifier.selectable(
            selected = selection.automaticSelected,
            enabled = enabled,
            role = Role.RadioButton,
            onClick = selection.onSelectAutomatic,
        ).testTag("singbox_auto_mode_item"),
        extraStatus = {
            if (selection.automaticSelected) {
                Text(
                    if (selection.automaticUnavailable) {
                        desktopString("desktop_singbox_auto_unavailable")
                    } else {
                        desktopString("desktop_singbox_auto_candidates", selection.automaticCandidateCount)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text2,
                )
            }
        },
    )
}

private fun LazyListScope.subscriptionItems(
    editor: SubscriptionEditor,
    state: SingboxSubscriptionState,
    actions: SingboxSubscriptionActions,
    selection: SingboxSubscriptionSelection,
    enabled: Boolean,
    canSelectCached: (String) -> Boolean,
    expandedSubscriptions: MutableMap<String, Boolean>,
    onEditStarted: () -> Unit,
) {
    val subscriptions = state.subscriptions
    val busyGroupId = state.refreshingSubscriptionId
    subscriptionInfoItem(subscriptions.isEmpty(), busyGroupId, selection.selectedSubscriptionProfileId == null)
    subscriptions.sortedBy(DesktopSubscriptionGroup::userOrder).forEach { group ->
        val expanded = expandedSubscriptions[group.id] ?: true
        item("subscription:" + group.id) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
                    .testTag(DESKTOP_SUBSCRIPTION_GROUP_TEST_TAG_PREFIX + group.id),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HorizontalDivider()
                SingboxSubscriptionHeader(
                    title = group.name,
                    status = desktopSubscriptionStatus(group),
                    expanded = expanded,
                    failed = group.lastRefreshErrorCode != null,
                    modifier = Modifier.clickable { expandedSubscriptions[group.id] = !expanded }
                        .testTag("singbox-group-toggle-" + group.id),
                ) {
                    SubscriptionProbeButton(group, state, actions, enabled)
                }
                if (expanded) {
                    SubscriptionDetails(group, enabled, editor, actions)
                    SubscriptionControls(group, editor, enabled, state, actions, onEditStarted)
                }
            }
        }
        val chainProfileIds = selection.chainProfileIds
        val sorted = sortDesktopSubscriptionProfiles(
            group.profiles, selection.sortSubscriptionProfilesByName, state.probe.results,
        )
        if (expanded) {
            items(sorted, key = { "profile:" + group.id + ":" + it.id }) { profile ->
                SubscriptionProfileRow(
                    profile = profile,
                    tag = DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + group.id + ":" + profile.id,
                    selectedProfileId = selection.selectedSubscriptionProfileId,
                    probeLabel = singboxProbeLabel(profile.id, state.probe),
                    chainOrder = chainProfileIds.indexOf(profile.id),
                    chainFull = chainProfileIds.size >= MAX_SINGBOX_CHAIN_PROFILES,
                    canSelect = canSelectCached(group.id),
                    canEditChain = enabled,
                    onSelect = { selection.onSelectSubscriptionProfile(profile) },
                    onToggleChain = { selection.onChainProfileToggle(profile.id, profile.id !in chainProfileIds) },
                )
            }
        }
    }
    subscriptionEditorItem(editor, enabled, state, actions, selection)
}

/** Android SingboxAdvancedSettingsScreen «Восстановить по умолчанию»: re-adds deleted preset subscriptions only. */
private fun LazyListScope.subscriptionInfoItem(empty: Boolean, busyGroupId: String?, noSelectedProfile: Boolean) {
    item("subscription-info") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (empty) {
                Text(desktopString("singbox_subscriptions_section"), style = MaterialTheme.typography.titleMedium)
                Text(
                    desktopSingboxText(
                        "Добавляйте источники VLESS, VMess, Trojan, Shadowsocks, sing-box JSON или Clash YAML.",
                        "Add VLESS, VMess, Trojan, Shadowsocks, sing-box JSON or Clash YAML sources.",
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = OzeroDesktopPalette.Text2,
                )
            }
            when (busyGroupId) {
                ALL_SUBSCRIPTIONS_REFRESH_ID -> ProfileMessageCard(
                    desktopSingboxText("Обновляются все подписки…", "Refreshing all subscriptions…"),
                )
                AUTO_SUBSCRIPTIONS_REFRESH_ID -> ProfileMessageCard(
                    desktopSingboxText(
                        "Выполняется автообновление подписок…", "Automatically refreshing subscriptions…",
                    ),
                )
            }
            if (noSelectedProfile) {
                Text(
                    desktopSingboxText(
                        "Для цепочки сначала выберите основной профиль из подписки.",
                        "Select a primary subscription profile before configuring a chain.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
    }
}

private fun LazyListScope.subscriptionEditorItem(
    editor: SubscriptionEditor,
    enabled: Boolean,
    state: SingboxSubscriptionState,
    actions: SingboxSubscriptionActions,
    selection: SingboxSubscriptionSelection,
) {
    val subscriptions = state.subscriptions
    item("subscriptions") {
        Column(
            modifier = Modifier.testTag(DESKTOP_SUBSCRIPTIONS_HEADER_TEST_TAG),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (subscriptions.any { it.profiles.isNotEmpty() } || state.probe.running || state.probe.cleanupPending) {
                SingboxProbeControls(state.probe, selection, actions, enabled)
                HorizontalDivider()
            }
            SubscriptionEditorFields(editor, enabled, state, actions)
            SingboxRestoreDefaults(
                subscriptions = subscriptions,
                enabled = enabled,
                onAddSubscription = { name, url -> actions.onAddSubscription(name, url) },
            )
            if (subscriptions.isEmpty()) {
                ProfileMessageCard(
                    desktopSingboxText(
                        "Подписок пока нет. Добавьте URL источника, чтобы загрузить серверы.",
                        "No subscriptions yet. Add a source URL to load servers.",
                    ),
                )
            }
        }
    }
}

@Composable
internal fun SingboxRestoreDefaults(
    subscriptions: List<DesktopSubscriptionGroup>,
    enabled: Boolean,
    onAddSubscription: (String, String) -> Unit,
    presets: List<DesktopSingboxPresetGroup> = DesktopSingboxPresets.groups,
) {
    var confirm by remember { mutableStateOf(false) }
    Text(
        desktopString("singbox_restore_defaults_hint"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton(
        onClick = { confirm = true },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag("singbox_restore_defaults_button"),
        shape = RoundedCornerShape(16.dp),
        colors = desktopSurfaceOutlinedButtonColors(),
    ) { Text(desktopString("singbox_restore_defaults_button")) }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(desktopString("singbox_restore_defaults_title")) },
            text = { Text(desktopString("singbox_restore_defaults_confirm")) },
            confirmButton = {
                TextButton(onClick = {
                    if (!enabled) return@TextButton
                    confirm = false
                    DesktopSingboxPresets.missing(subscriptions, presets).forEach { onAddSubscription(it.name, it.url) }
                }, enabled = enabled) { Text(desktopString("singbox_restore_defaults_button")) }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text(desktopString("singbox_cancel")) }
            },
        )
    }
}

@Composable
private fun SubscriptionEditorFields(
    editor: SubscriptionEditor,
    enabled: Boolean,
    state: SingboxSubscriptionState,
    actions: SingboxSubscriptionActions,
) {
    val subscriptions = state.subscriptions
    val busyGroupId = state.refreshingSubscriptionId
    val source = editor.editingSource
    val sourceUnchanged = source?.let { original ->
        subscriptions.any { it.id == original.id && it.name == original.name && it.url == original.url }
    } ?: true
    SingboxSubscriptionFields(
        name = editor.name,
        url = editor.url,
        labels = SingboxSubscriptionFieldLabels(
            name = desktopString("singbox_group_name_hint"), url = desktopString("singbox_group_url_hint"),
        ),
        onNameChange = { editor.name = it.take(128) },
        onUrlChange = { editor.url = it.take(4096) },
        nameEnabled = enabled,
        urlEnabled = enabled && source?.local != true,
    )
    Button(
        onClick = {
            val currentEditId = editor.editingSource?.id
            val committed = if (currentEditId == null) {
                actions.onAddSubscription(editor.name.trim(), editor.url.trim())
            } else {
                actions.onEditSubscription(currentEditId, editor.name.trim(), editor.url.trim())
            }
            if (committed) {
                editor.name = ""
                editor.url = ""
                editor.editingSource = null
            }
        },
        enabled = enabled &&
            sourceUnchanged &&
            editor.name.isNotBlank() &&
            (source?.local == true || editor.url.isNotBlank()),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
    ) {
        Text(
            if (source == null) {
                desktopString("singbox_add_group_button")
            } else {
                desktopSingboxText("Сохранить подписку", "Save subscription")
            },
        )
    }
    if (!sourceUnchanged) {
        ProfileMessageCard(
            desktopSingboxText(
                "Подписка изменилась или удалена. Отмените изменение и откройте источник заново.",
                "The subscription changed or was removed. Cancel editing and reopen it.",
            ),
        )
    }
    if (subscriptions.any { !it.local }) {
        OutlinedButton(
            onClick = actions.onRefreshAllSubscriptions,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = desktopSurfaceOutlinedButtonColors(),
        ) {
            Text(
                if (busyGroupId == ALL_SUBSCRIPTIONS_REFRESH_ID) {
                    desktopSingboxText("Обновление подписок…", "Refreshing subscriptions…")
                } else {
                    desktopString("singbox_refresh_all_button")
                },
            )
        }
    }
    if (source != null) {
        TextButton(
            onClick = {
                editor.editingSource = null
                editor.name = ""
                editor.url = ""
            },
            enabled = enabled,
            colors = desktopSurfaceTextButtonColors(),
        ) { Text(desktopSingboxText("Отменить изменение", "Cancel editing")) }
    }
}

@Composable
private fun desktopSubscriptionStatus(group: DesktopSubscriptionGroup): String {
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
private fun SubscriptionDetails(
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
    Text(
        desktopSingboxText("Серверов: ${group.profiles.size}", "Servers: ${group.profiles.size}") +
            (
                if (group.serverCount > group.profiles.size) {
                    desktopSingboxText(" (лимит списка)", " (list limit)")
                } else {
                    ""
                }
            ) +
                subscriptionQuotaLabel(group),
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
private fun SubscriptionProbeButton(
    group: DesktopSubscriptionGroup,
    state: SingboxSubscriptionState,
    actions: SingboxSubscriptionActions,
    enabled: Boolean,
) {
    TextButton(
        onClick = {
            if (group.profiles.any { it.id in state.probe.pending }) {
                actions.onStopProbe()
            } else {
                actions.onProbe(group.id)
            }
        },
        enabled = enabled &&
            group.profiles.isNotEmpty() ||
            group.profiles.any { it.id in state.probe.pending },
        modifier = Modifier.testTag("singbox-probe-group-" + group.id),
        colors = desktopSurfaceTextButtonColors(),
    ) {
        Text(
            if (group.profiles.any {
                    it.id in state.probe.pending
                }
            ) {
                desktopSingboxText("Отменить тест", "Cancel test")
            } else {
                desktopString("singbox_group_ping")
            }
        )
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun SubscriptionControls(
    group: DesktopSubscriptionGroup,
    editor: SubscriptionEditor,
    enabled: Boolean,
    state: SingboxSubscriptionState,
    actions: SingboxSubscriptionActions,
    onEditStarted: () -> Unit,
) {
    val subscriptions = state.subscriptions
    val busyGroupId = state.refreshingSubscriptionId
    val moveUp = desktopSingboxText("Переместить подписку «${group.name}» вверх", "Move subscription ${group.name} up")
    val moveDown = desktopSingboxText(
        "Переместить подписку «${group.name}» вниз", "Move subscription ${group.name} down",
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(
            onClick = {
                editor.editingSource = group
                editor.name = group.name
                editor.url = group.url
                onEditStarted()
            },
            enabled = enabled,
            colors = desktopSurfaceTextButtonColors(),
        ) { Text(desktopSingboxText("Изменить", "Edit")) }
        TextButton(
            onClick = { actions.onMoveSubscription(group.id, -1) },
            modifier = Modifier.semantics {
                contentDescription = moveUp
            },
            enabled = enabled && group.userOrder > 0,
            colors = desktopSurfaceTextButtonColors(),
        ) { Text("↑") }
        TextButton(
            onClick = { actions.onMoveSubscription(group.id, 1) },
            modifier = Modifier.semantics {
                contentDescription = moveDown
            },
            enabled = enabled && group.userOrder < subscriptions.size - 1,
            colors = desktopSurfaceTextButtonColors(),
        ) { Text("↓") }
        if (!group.local) {
            TextButton(
                onClick = { actions.onRefreshSubscription(group.id) },
                enabled = enabled,
                colors = desktopSurfaceTextButtonColors(),
            ) { Text(desktopString(if (busyGroupId == group.id) "singbox_refreshing" else "singbox_group_refresh")) }
        }
        TextButton(
            onClick = { editor.pendingRemoveId = group.id },
            enabled = enabled,
            modifier = Modifier.testTag("$DESKTOP_SUBSCRIPTION_REMOVE_TEST_TAG_PREFIX${group.id}"),
            colors = desktopSurfaceTextButtonColors(),
        ) { Text(desktopString("singbox_group_delete")) }
    }
    if (!group.local) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                desktopSingboxText("Обновлять автоматически", "Update automatically"), Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            Switch(
                checked = group.autoUpdate,
                onCheckedChange = { actions.onToggleAutoUpdate(group.id, it) },
                enabled = enabled,
            )
        }
    }
}

@Composable
private fun SubscriptionDialogs(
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

@Composable
private fun ChainRecoveryControls(
    subscriptions: List<DesktopSubscriptionGroup>,
    selection: SingboxSubscriptionSelection,
    enabled: Boolean,
) {
    val ids = selection.chainProfileIds
    if (ids.isEmpty()) return
    val profiles = remember(subscriptions) { subscriptions.flatMap { it.profiles }.associateBy { it.id } }
    val present = profiles.keys
    val selectedIsHop = selection.selectedSubscriptionProfileId?.let { it in ids } == true
    val canReorder = enabled && !selectedIsHop && ids.all { it in present }
    ids.forEachIndexed { index, id ->
        profiles[id]?.let { profile ->
            SingboxChainStepRow(
                presentation = SingboxChainStepPresentation(
                    name = profile.name,
                    stepLabel = desktopString("singbox_chain_step", index + 1),
                    removeLabel = desktopString("singbox_chain_remove"),
                    first = index == 0 || !canReorder,
                    last = index == ids.lastIndex || !canReorder,
                    enabled = enabled,
                ),
                onRemove = { selection.onChainProfileToggle(id, false) },
                onMoveUp = { selection.onMoveChainProfile(id, -1) },
                onMoveDown = { selection.onMoveChainProfile(id, 1) },
                testTagPrefix = "desktop-singbox-chain-$id-",
            )
        }
    }
    if (ids.size >= MAX_SINGBOX_CHAIN_PROFILES) {
        Text(
            desktopSingboxText(
                "Достигнут лимит: $MAX_SINGBOX_CHAIN_PROFILES узлов.",
                "The limit of $MAX_SINGBOX_CHAIN_PROFILES nodes has been reached.",
            ),
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (ids.any { it !in present }) {
        Text(
            desktopSingboxText(
                "В подписках больше нет части узлов. Обновите подписку или явно уберите их, чтобы изменить маршрут.",
                "Some nodes are no longer in subscriptions. Refresh or remove them to change the route.",
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        ids.forEachIndexed { index, id ->
            if (id !in present) {
                OutlinedButton(onClick = { selection.onRemoveMissingChainProfile(id) }, enabled = enabled) {
                    Text(
                        desktopSingboxText(
                            "Убрать недоступный узел ${index + 1}", "Remove unavailable node ${index + 1}",
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun SubscriptionProfileRow(
    profile: DesktopSubscriptionProfile,
    tag: String,
    selectedProfileId: String?,
    probeLabel: String,
    chainOrder: Int,
    chainFull: Boolean,
    canSelect: Boolean,
    canEditChain: Boolean,
    onSelect: () -> Unit,
    onToggleChain: () -> Unit,
) {
    val selected = selectedProfileId == profile.id
    Column(modifier = Modifier.fillMaxWidth().testTag(tag + "-row")) {
        SingboxProfileSelectionRow(
            selected = selected,
            enabled = canSelect,
            title = profile.name,
            subtitle = if (selected) {
                desktopSingboxText("Выбран", "Selected")
            } else {
                desktopSingboxText("Выбрать", "Select")
            },
            modifier = Modifier.testTag(tag).selectable(
                selected = selected,
                enabled = canSelect && !selected,
                role = Role.RadioButton,
                onClick = onSelect,
            ),
            status = { Text(probeLabel, style = MaterialTheme.typography.labelSmall, maxLines = 1) },
        )
        TextButton(
            onClick = onToggleChain,
            enabled = canToggleChainProfile(profile.id, selectedProfileId, chainOrder, chainFull, canEditChain),
            modifier = Modifier.align(Alignment.End),
            colors = desktopSurfaceTextButtonColors(),
        ) {
            Text(
                if (chainOrder >= 0) {
                    desktopSingboxText("Узел ${chainOrder + 1}", "Node ${chainOrder + 1}")
                } else {
                    desktopSingboxText("Добавить в цепочку", "Add to chain")
                },
            )
        }
    }
}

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
private fun subscriptionErrorLabel(code: String): String = when (code) {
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

private fun chooseSingboxExportFile(languageTag: String): File? {
    val russian = languageTag.startsWith("ru", ignoreCase = true)
    val chooser = JFileChooser().apply {
        dialogTitle = if (russian) "Экспорт профиля sing-box" else "Export sing-box profile"
        fileFilter = FileNameExtensionFilter(
            if (russian) "Профиль sing-box (*.json)" else "Sing-box profile (*.json)", "json",
        )
        selectedFile = File("sing-box-profile.json")
    }
    return if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}

@Composable
internal fun SingboxProfileSummary(
    profile: SingboxDesktopProfile,
    selectionSaved: Boolean,
    subscriptionProfile: Boolean,
    onSaveSelection: () -> Unit,
    chooseExportFile: (() -> File?)? = null,
    canSave: Boolean = true,
) {
    // Consent and outcome apply to these exact profile bytes, not to the next server.
    var confirmExport by remember(profile.sourceJson) { mutableStateOf(false) }
    var exportError by remember(profile.sourceJson) { mutableStateOf(false) }
    var exportComplete by remember(profile.sourceJson) { mutableStateOf(false) }
    val languageTag = LocalDesktopLanguageTag.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SingboxProfileDescription(profile, subscriptionProfile, selectionSaved)
            Button(
                onClick = onSaveSelection,
                enabled = canSave && !selectionSaved,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = OzeroDesktopPalette.StateConnected,
                    contentColor = OzeroDesktopPalette.Ink,
                ),
            ) {
                Text(
                    if (selectionSaved) {
                        desktopSingboxText("Выбор сохранён", "Selection saved")
                    } else {
                        desktopSingboxText("Сохранить выбранный профиль", "Save selected profile")
                    },
                )
            }
            OutlinedButton(
                onClick = {
                    confirmExport = true
                    exportError = false
                    exportComplete = false
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(desktopSingboxText("Экспортировать JSON-профиль", "Export JSON profile"))
            }
            if (exportError) {
                ProfileMessageCard(
                    desktopSingboxText(
                        "Не удалось экспортировать профиль. Выберите доступное место и повторите попытку.",
                        "Could not export the profile. Choose an accessible location and try again.",
                    ),
                )
            }
            if (exportComplete) {
                ProfileMessageCard(desktopSingboxText("JSON-профиль экспортирован.", "JSON profile exported."))
            }
        }
    }
    if (confirmExport) {
        AlertDialog(
            onDismissRequest = { confirmExport = false },
            title = { Text(desktopSingboxText("Экспортировать профиль sing-box?", "Export sing-box profile?")) },
            text = {
                Text(
                    desktopSingboxText(
                        "JSON-файл содержит адреса серверов и данные аутентификации. Храните его в безопасном месте.",
                        "The JSON file contains server addresses and authentication data. Store it safely.",
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmExport = false
                        (
                            chooseExportFile?.invoke() ?: if (chooseExportFile == null) {
                                chooseSingboxExportFile(languageTag)
                            } else {
                                null
                            }
                            )?.let { file ->
                            val selected = file.toPath()
                            val destination = if (selected.fileName.toString().endsWith(".json", ignoreCase = true)) {
                                selected
                            } else {
                                selected.resolveSibling(selected.fileName.toString() + ".json")
                            }
                            val result = runCatching {
                                DesktopSingboxProfileExport().write(destination, profile.sourceJson)
                            }
                            exportError = result.isFailure
                            exportComplete = result.isSuccess
                        }
                    },
                ) {
                    Text(desktopSingboxText("Выбрать файл", "Choose file"))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmExport = false }) { Text(desktopString("singbox_cancel")) }
            },
        )
    }
}

@Composable
private fun SingboxProfileDescription(
    profile: SingboxDesktopProfile,
    subscriptionProfile: Boolean,
    selectionSaved: Boolean,
) {
    Text(
        text = if (subscriptionProfile) {
            desktopSingboxText("Сервер из подписки", "Subscription server")
        } else {
            desktopSingboxText("Импортированный профиль", "Imported profile")
        },
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    )
    Text("${desktopString("desktop_tun_internal")} · SOCKS5")
    Text("${profile.socksHost}:${profile.socksPort}", style = MaterialTheme.typography.bodyMedium)
    Text(
        text = desktopSingboxText(
            "Серверов маршрута: ${profile.upstreamHosts.size}",
            "Route servers: ${profile.upstreamHosts.size}",
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = OzeroDesktopPalette.Text2,
    )
    profile.upstreamHosts.take(MAX_VISIBLE_UPSTREAM_HOSTS).forEach { host ->
        Text(host, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
    }
    if (profile.upstreamHosts.size > MAX_VISIBLE_UPSTREAM_HOSTS) {
        Text(
            text = desktopSingboxText(
                "И ещё ${profile.upstreamHosts.size - MAX_VISIBLE_UPSTREAM_HOSTS}",
                "And ${profile.upstreamHosts.size - MAX_VISIBLE_UPSTREAM_HOSTS} more",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
    }
    Text(
        text = if (subscriptionProfile) {
            desktopSingboxText(
                "Данные этого сервера хранятся в приватном файле подписок.",
                "This server is stored in the private subscriptions file.",
            )
        } else if (selectionSaved) {
            desktopSingboxText(
                "Профиль сохранён в приватном файле пользователя.",
                "The profile is stored in a private user file.",
            )
        } else {
            desktopSingboxText(
                "При сохранении выбора профиль и ключи будут записаны в приватный файл пользователя.",
                "Saving the selection writes the profile and keys to a private user file.",
            )
        },
        style = MaterialTheme.typography.bodySmall,
        color = OzeroDesktopPalette.Text2,
    )
}

@Composable
private fun ProfileMessageCard(message: String) {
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

private const val MAX_VISIBLE_UPSTREAM_HOSTS = 5
private const val MAX_SHARE_IMPORT_CHARACTERS = 256 * 1024
