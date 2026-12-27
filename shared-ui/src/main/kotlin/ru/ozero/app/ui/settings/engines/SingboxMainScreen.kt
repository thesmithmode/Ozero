package ru.ozero.app.ui.settings.engines

import ru.ozero.app.ui.settings.SettingsToggle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal data class SingboxMainProfile(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val selected: Boolean = false,
    val testing: Boolean = false,
    val pending: Boolean = false,
    val status: String = "",
    val latencyMs: Long? = null,
    val probeFailed: Boolean = false,
    val enabled: Boolean = true,
    val testTag: String? = null,
    val pinned: Boolean = false,
    val pinEnabled: Boolean = true,
)

internal data class SingboxMainMenuAction(val id: String, val label: String, val enabled: Boolean = true)

@Suppress("LongParameterList")
internal data class SingboxMainGroup(
    val id: String,
    val title: String,
    val status: String,
    val expanded: Boolean,
    val failed: Boolean,
    val refreshing: Boolean,
    val pinging: Boolean,
    val hasRefreshSource: Boolean,
    val error: String?,
    val profiles: List<SingboxMainProfile>,
    val extraActions: List<SingboxMainMenuAction> = emptyList(),
    val countryCodes: Set<String> = emptySet(),
    val excludedCountries: Set<String> = emptySet(),
    val autoSelected: Boolean = false,
    val policyEnabled: Boolean = true,
    val toggleEnabled: Boolean = true,
    val pingEnabled: Boolean = true,
    val refreshEnabled: Boolean = true,
    val deleteEnabled: Boolean = true,
    val testTag: String? = null,
    val toggleTag: String? = null,
    val menuTag: String? = null,
)

internal data class SingboxMainChainEntry(
    val id: String,
    val name: String,
    val stepLabel: String = "",
    val enabled: Boolean = true,
    val testTagPrefix: String? = null,
    val removeEnabled: Boolean = enabled,
)

const val SINGBOX_BYEDPI_CHAIN_LABEL = "Sing-box → ByeDPI"

@Suppress("LongParameterList")
internal data class SingboxMainState(
    val groups: List<SingboxMainGroup>,
    val autoSelected: Boolean,
    val currentServer: String?,
    val chain: List<SingboxMainChainEntry>,
    val chainAddable: List<SingboxMainChainEntry>,
    val showChain: Boolean,
    val pinging: Boolean,
    val refreshing: Boolean,
    val canRefreshAll: Boolean,
    val showAddMenu: Boolean,
    val showAddGroup: Boolean,
    val addGroupName: String,
    val addGroupUrl: String,
    val addGroupError: String?,
    val showManualLinks: Boolean,
    val manualInput: String,
    val manualGroupName: String,
    val manualError: String?,
    val savingManual: Boolean,
    val showInsecureConfirmation: Boolean,
    val menuActions: List<SingboxMainMenuAction> = emptyList(),
    val autoEnabled: Boolean = true,
    val chainEnabled: Boolean = true,
    val byeDpiChainEnabled: Boolean = false,
    val byeDpiChainAvailable: Boolean = false,
    val byeDpiChainEditable: Boolean = true,
    val pingAllEnabled: Boolean = true,
    val addEnabled: Boolean = true,
    val addSubscriptionEnabled: Boolean = true,
    val manualLinksEnabled: Boolean = true,
    val importFileEnabled: Boolean = true,
    val missingPinnedProfileId: String? = null,
    val unpinMissingEnabled: Boolean = true,
    val addGroupConfirmEnabled: Boolean = true,
    val canCancelRefresh: Boolean = true,
    val listTag: String? = null,
    val virtualizeProfiles: Boolean = false,
)

@Suppress("LongParameterList")
internal data class SingboxMainLabels(
    val title: String, val autoTitle: String, val autoDescription: String,
    val chainTitle: String, val chainSummary: String, val chainEmpty: String,
    val chainAdd: String, val chainRemove: String,
    val ping: String, val refresh: String, val delete: String, val noProfiles: String,
    val addSubscription: String, val addManual: String, val addFile: String,
    val pingAll: String, val refreshAll: String, val cancel: String, val save: String,
    val deleteTitle: String, val deleteMessage: (String) -> String,
    val insecureTitle: String, val insecureMessage: String, val insecureConfirm: String,
    val probeTitle: String, val probeMessage: String, val probeConfirm: String,
    val addGroupTitle: String, val addGroupConfirm: String,
    val groupName: String, val groupUrl: String, val groupNamePlaceholder: String,
    val manualName: String,
    val missingGroupMessage: String? = null,
    val groupAuto: String = "",
    val excluded: String = "",
    val pin: String = "",
    val unpin: String = "",
    val groupSettings: String = "",
)

@Suppress("LongParameterList")
internal data class SingboxMainActions(
    val back: () -> Unit,
    val openAdvanced: () -> Unit,
    val selectAuto: () -> Unit,
    val selectProfile: (String) -> Unit,
    val toggleGroup: (String) -> Unit,
    val refreshGroup: (String) -> Unit,
    val pingGroup: (String) -> Unit,
    val deleteGroup: (String) -> Unit,
    val cancelRefresh: () -> Unit,
    val cancelPing: () -> Unit,
    val refreshAll: () -> Unit,
    val pingAll: () -> Unit,
    val chainAdd: (String) -> Unit,
    val chainRemove: (String) -> Unit,
    val chainMove: (String, Int) -> Unit,
    val showAddMenu: (Boolean) -> Unit,
    val showAddGroup: (Boolean) -> Unit,
    val addGroupName: (String) -> Unit,
    val addGroupUrl: (String) -> Unit,
    val confirmAddGroup: () -> Unit,
    val showManualLinks: (Boolean) -> Unit,
    val manualInput: (String) -> Unit,
    val manualGroupName: (String) -> Unit,
    val confirmManual: () -> Unit,
    val importFile: () -> Unit,
    val confirmInsecure: (Boolean) -> Unit,
    val selectAutoGroup: (String) -> Unit = {},
    val setExcludedCountries: (String, Set<String>) -> Unit = { _, _ -> },
    val pinProfile: (String, Boolean) -> Unit = { _, _ -> },
    val groupExtra: (String, String) -> Unit = { _, _ -> },
    val byeDpiChainChange: (Boolean) -> Unit = {},
    val menuAction: (String) -> Unit = {},
)

@Suppress("LongMethod", "CyclomaticComplexMethod", "CognitiveComplexMethod", "NestedBlockDepth")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SingboxMainScreen(
    state: SingboxMainState,
    labels: SingboxMainLabels,
    actions: SingboxMainActions,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    extraDialogs: @Composable () -> Unit = {},
) {
    var deleting by remember { mutableStateOf<SingboxMainGroup?>(null) }
    var countryGroup by remember { mutableStateOf<String?>(null) }
    var countryDraft by remember { mutableStateOf<Set<String>>(emptySet()) }
    countryGroup?.let { id ->
        val group = state.groups.firstOrNull { it.id == id }
        if (group != null) {
            val countries = gfVpnCountryItems((group.countryCodes + group.excludedCountries).map { it to emptyList() })
            AlertDialog(
                onDismissRequest = { countryGroup = null }, title = { Text(labels.excluded) },
                text = {
                    LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                        items(countries, key = { it.code }) { country ->
                            Row(
                                modifier = Modifier.fillMaxWidth().testTag("singbox-country-${country.code}")
                                    .toggleable(
                                        value = country.code in countryDraft,
                                        role = Role.Checkbox,
                                        onValueChange = { checked ->
                                            countryDraft = if (checked) {
                                                countryDraft + country.code
                                            } else {
                                                countryDraft - country.code
                                            }
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = country.code in countryDraft, onCheckedChange = null)
                                Text("${country.flag} ${country.name}")
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        actions.setExcludedCountries(id, countryDraft)
                        countryGroup = null
                    }) { Text(labels.save) }
                },
                dismissButton = { TextButton(onClick = { countryGroup = null }) { Text(labels.cancel) } },
            )
        }
    }
    var confirmProbe by remember { mutableStateOf(false) }
    var addChain by remember { mutableStateOf(false) }
    if (state.showInsecureConfirmation) {
        SingboxConfirmDialog(
            labels.insecureTitle, labels.insecureMessage, labels.insecureConfirm, labels.cancel,
            onConfirm = { actions.confirmInsecure(true) }, onDismiss = { actions.confirmInsecure(false) },
        )
    }
    deleting?.let { group ->
        val current = state.groups.firstOrNull { it.id == group.id }
        val message = if (labels.missingGroupMessage != null) {
            current?.let { labels.deleteMessage(it.title) } ?: labels.missingGroupMessage
        } else {
            labels.deleteMessage(group.title)
        }
        SingboxConfirmDialog(
            labels.deleteTitle, message, labels.delete, labels.cancel,
            onConfirm = {
                deleting = null
                if (state.groups.any { it.id == group.id && it.deleteEnabled }) actions.deleteGroup(group.id)
            },
            onDismiss = { deleting = null },
            confirmEnabled = state.groups.any { it.id == group.id && it.deleteEnabled },
        )
    }
    if (confirmProbe) {
        SingboxConfirmDialog(
            labels.probeTitle, labels.probeMessage, labels.probeConfirm, labels.cancel,
            onConfirm = {
                confirmProbe = false
                actions.pingAll()
            },
            onDismiss = { confirmProbe = false },
        )
    }
    if (state.showAddGroup) {
        SingboxSubscriptionEditorDialog(
            name = state.addGroupName, url = state.addGroupUrl,
            labels = SingboxSubscriptionFieldLabels(labels.groupName, labels.groupUrl, labels.groupNamePlaceholder),
            title = labels.addGroupTitle, confirmLabel = labels.addGroupConfirm, cancelLabel = labels.cancel,
            error = state.addGroupError, onNameChanged = actions.addGroupName, onUrlChanged = actions.addGroupUrl,
            onConfirm = actions.confirmAddGroup, onDismiss = { actions.showAddGroup(false) },
            confirmEnabled = state.addGroupConfirmEnabled,
        )
    }
    if (state.showManualLinks) {
        AlertDialog(
            onDismissRequest = { actions.showManualLinks(false) }, title = { Text(labels.addManual) },
            text = {
                Column {
                    OutlinedTextField(
                        value = state.manualGroupName, enabled = !state.savingManual,
                        onValueChange = actions.manualGroupName, label = { Text(labels.manualName) },
                        placeholder = { Text(labels.groupNamePlaceholder) },
                        modifier = Modifier.fillMaxWidth().testTag("singbox_manual_name"), singleLine = true,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = state.manualInput, enabled = !state.savingManual,
                        onValueChange = actions.manualInput,
                        modifier = Modifier.fillMaxWidth().testTag("singbox_manual_input"),
                        placeholder = { Text("vless://, vmess://, trojan://, ss://") },
                        isError = state.manualError != null,
                        supportingText = if (state.manualError != null) {
                            { Text(state.manualError) }
                        } else {
                            null
                        },
                        singleLine = false, minLines = 3,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = actions.confirmManual, enabled = !state.savingManual,
                    modifier = Modifier.testTag("singbox_manual_save"),
                ) { Text(labels.save) }
            },
            dismissButton = { TextButton(onClick = { actions.showManualLinks(false) }) { Text(labels.cancel) } },
        )
    }
    extraDialogs()
    Scaffold(modifier = modifier, topBar = {
        TopAppBar(title = { Text(labels.title, style = MaterialTheme.typography.titleMedium) }, navigationIcon = {
            IconButton(onClick = actions.back, modifier = Modifier.testTag("singbox_back_button")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
            }
        }, actions = {
            Box {
                IconButton(
                    onClick = { actions.showAddMenu(true) }, enabled = state.addEnabled,
                    modifier = Modifier.size(40.dp).testTag("singbox_add_button"),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                }
                DropdownMenu(expanded = state.showAddMenu, onDismissRequest = { actions.showAddMenu(false) }) {
                    DropdownMenuItem(
                        text = { Text(labels.addSubscription) }, enabled = state.addSubscriptionEnabled, onClick = {
                            actions.showAddMenu(false)
                            actions.showAddGroup(true)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(labels.addManual) }, enabled = state.manualLinksEnabled,
                        onClick = { actions.showManualLinks(true) },
                    )
                    DropdownMenuItem(text = { Text(labels.addFile) }, enabled = state.importFileEnabled, onClick = {
                        actions.showAddMenu(false)
                        actions.importFile()
                    })
                }
            }
            if (state.pinging) {
                IconButton(
                    onClick = actions.cancelPing,
                    modifier = Modifier.size(40.dp).testTag("singbox_cancel_ping_button"),
                ) {
                    Icon(Icons.Default.Close, contentDescription = null)
                }
            } else {
                TextButton(
                    onClick = { confirmProbe = true },
                    enabled = state.groups.isNotEmpty() && state.pingAllEnabled,
                    modifier = Modifier.testTag("singbox_ping_all_button"),
                ) {
                    Text(labels.pingAll, style = MaterialTheme.typography.labelMedium)
                }
            }
            if (state.refreshing && state.canCancelRefresh) {
                IconButton(
                    onClick = actions.cancelRefresh,
                    modifier = Modifier.size(40.dp).testTag("singbox_cancel_refresh_button"),
                ) {
                    Icon(Icons.Default.Close, contentDescription = null)
                }
            } else if (state.refreshing) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                IconButton(
                    onClick = actions.refreshAll, enabled = state.canRefreshAll,
                    modifier = Modifier.size(40.dp).testTag("singbox_refresh_all_button"),
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = labels.refreshAll)
                }
            }
            SingboxMainMenu(state, labels, actions)
            IconButton(
                onClick = actions.openAdvanced,
                modifier = Modifier.size(40.dp).testTag("singbox_advanced_settings_button"),
            ) {
                Icon(Icons.Default.Settings, contentDescription = null)
            }
        })
    }) { padding ->
        SingboxSettingsContent(
            modifier = (state.listTag?.let { Modifier.testTag(it) } ?: Modifier)
                .padding(padding).padding(horizontal = 16.dp),
            listState = listState,
            leading = { Spacer(Modifier.height(8.dp)) },
            autoSelection = {
                SingboxAutoSelectionRow(
                    state.autoSelected, state.autoEnabled, labels.autoTitle, labels.autoDescription,
                    modifier = Modifier.clickable(enabled = state.autoEnabled, onClick = actions.selectAuto)
                        .testTag("singbox_auto_mode_item"),
                )
                state.currentServer?.let {
                    Text(
                        it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
                    )
                }
                Spacer(Modifier.height(4.dp))
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))
            },
            chain = {
                if (state.byeDpiChainAvailable || state.byeDpiChainEnabled) {
                    SettingsToggle(
                        label = SINGBOX_BYEDPI_CHAIN_LABEL,
                        checked = state.byeDpiChainEnabled,
                        enabled = state.byeDpiChainEditable,
                        modifier = Modifier.testTag("singbox_bye_dpi_chain"),
                        onChange = { enabled ->
                            if (state.byeDpiChainEditable && (!enabled || state.byeDpiChainAvailable)) {
                                actions.byeDpiChainChange(enabled)
                            }
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                }
                if (state.showChain) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SingboxChainHeading(
                            labels.chainTitle, labels.chainSummary, labels.chainEmpty.takeIf { state.chain.isEmpty() },
                        )
                        state.chain.forEachIndexed { index, entry ->
                            SingboxChainStepRow(
                                SingboxChainStepPresentation(
                                    entry.name, entry.stepLabel, labels.chainRemove,
                                    first = index == 0, last = index == state.chain.lastIndex,
                                    enabled = state.chainEnabled && entry.enabled,
                                    removeEnabled = state.chainEnabled && entry.removeEnabled,
                                ),
                                onRemove = { actions.chainRemove(entry.id) },
                                onMoveUp = { actions.chainMove(entry.id, -1) },
                                onMoveDown = { actions.chainMove(entry.id, 1) },
                                testTagPrefix = entry.testTagPrefix,
                            )
                        }
                        if (state.chain.isNotEmpty()) Spacer(Modifier.height(8.dp))
                        TextButton(
                            onClick = { addChain = true },
                            enabled = state.chainEnabled && state.chainAddable.any { it.enabled },
                            modifier = Modifier.testTag("singbox_chain_add"),
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(labels.chainAdd)
                        }
                        if (addChain) {
                            AlertDialog(
                                onDismissRequest = { addChain = false }, title = { Text(labels.chainAdd) },
                                text = {
                                    LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                                        items(state.chainAddable, key = { it.id }) { entry ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth()
                                                    .clickable(enabled = entry.enabled) {
                                                        addChain = false
                                                        actions.chainAdd(entry.id)
                                                    }.padding(vertical = 12.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(entry.name, style = MaterialTheme.typography.bodyMedium)
                                            }
                                        }
                                    }
                                }, confirmButton = {}, dismissButton = {
                                    TextButton(onClick = { addChain = false }) { Text(labels.cancel) }
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(8.dp))
                }
            },
            groups = {
                state.groups.forEach { group ->
                    item(key = "subscription:${group.id}") {
                        Column(modifier = group.testTag?.let { Modifier.testTag(it) } ?: Modifier) {
                            SingboxMainGroupItem(
                                group, labels, actions, state.canCancelRefresh,
                                renderProfiles = !state.virtualizeProfiles, onDelete = { deleting = group },
                                onCountries = {
                                    countryDraft = group.excludedCountries
                                    countryGroup = group.id
                                },
                            )
                            if (!state.virtualizeProfiles || !group.expanded || group.profiles.isEmpty()) {
                                Spacer(Modifier.height(4.dp))
                            }
                        }
                    }
                    if (state.virtualizeProfiles && group.expanded) {
                        items(group.profiles, key = { "profile:${group.id}:${it.id}" }) { profile ->
                            SingboxMainProfileItem(profile, labels, actions)
                        }
                        if (group.profiles.isNotEmpty()) {
                            item(key = "subscription-spacing:${group.id}") {
                                Spacer(Modifier.height(4.dp))
                            }
                        }
                    }
                }
            }, trailing = { Spacer(Modifier.height(24.dp)) },
        )
    }
}

@Suppress("CyclomaticComplexMethod", "CognitiveComplexMethod", "NestedBlockDepth")
@Composable
private fun SingboxMainGroupItem(
    group: SingboxMainGroup, labels: SingboxMainLabels, actions: SingboxMainActions,
    canCancelRefresh: Boolean, renderProfiles: Boolean, onDelete: () -> Unit, onCountries: () -> Unit,
) {
    Column {
        SingboxSubscriptionHeader(
            group.title, group.status, group.expanded, group.failed,
            modifier = (group.toggleTag?.let { Modifier.testTag(it) } ?: Modifier)
                .clickable(enabled = group.toggleEnabled) { actions.toggleGroup(group.id) },
        ) {
            if (group.refreshing || group.pinging) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                if (!group.refreshing || canCancelRefresh) {
                    IconButton(
                        onClick = if (group.refreshing) actions.cancelRefresh else actions.cancelPing,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(Icons.Default.Close, contentDescription = null)
                    }
                }
            } else {
                TextButton(onClick = { actions.pingGroup(group.id) }, enabled = group.pingEnabled) {
                    Text(labels.ping, style = MaterialTheme.typography.labelSmall)
                }
                if (group.hasRefreshSource) {
                    IconButton(
                        onClick = { actions.refreshGroup(group.id) }, enabled = group.refreshEnabled,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = labels.refresh)
                    }
                }
            }
            IconButton(
                onClick = onDelete, enabled = group.deleteEnabled,
                modifier = Modifier.size(36.dp).testTag("singbox_delete_group_${group.id}"),
            ) {
                Icon(Icons.Default.Delete, contentDescription = labels.delete)
            }
            var expanded by remember { mutableStateOf(false) }
            Box {
                IconButton(
                    onClick = { expanded = true },
                    modifier = (group.menuTag?.let { Modifier.testTag(it) } ?: Modifier).size(36.dp),
                ) {
                    Icon(Icons.Default.MoreVert, contentDescription = labels.groupSettings)
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    DropdownMenuItem(
                        text = { Text(labels.excluded) }, enabled = group.policyEnabled,
                        onClick = {
                            expanded = false
                            onCountries()
                        },
                    )
                    group.extraActions.forEach { action ->
                        DropdownMenuItem(text = { Text(action.label) }, enabled = action.enabled, onClick = {
                            expanded = false
                            actions.groupExtra(group.id, action.id)
                        })
                    }
                }
            }
        }
        TextButton(
            onClick = { actions.selectAutoGroup(group.id) }, enabled = group.policyEnabled,
            modifier = Modifier.padding(start = 28.dp).testTag("singbox-group-auto-${group.id}")
                .semantics { selected = group.autoSelected },
        ) {
            RadioButton(selected = group.autoSelected, onClick = null, enabled = group.policyEnabled)
            Text(labels.groupAuto)
        }
        if (group.expanded) {
            group.error?.let { error ->
                Text(
                    error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 28.dp, bottom = 8.dp),
                )
            }
            if (group.profiles.isEmpty() && !group.refreshing && group.error == null) {
                Text(
                    labels.noProfiles, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 28.dp, bottom = 8.dp),
                )
            } else if (renderProfiles) {
                group.profiles.forEach { profile -> SingboxMainProfileItem(profile, labels, actions) }
            }
        }
    }
}

@Composable
private fun SingboxMainProfileItem(
    profile: SingboxMainProfile,
    labels: SingboxMainLabels,
    actions: SingboxMainActions,
) {
    val profileModifier = profile.testTag?.let { Modifier.testTag(it) } ?: Modifier
    SingboxProfileSelectionRow(
        profile.selected, profile.enabled, profile.title, profile.subtitle,
        modifier = profileModifier.clickable(enabled = profile.enabled) { actions.selectProfile(profile.id) },
        status = {
            when {
                profile.testing -> CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                profile.pending -> Unit
                else -> Text(
                    profile.status, style = MaterialTheme.typography.labelSmall,
                    color = when {
                        profile.latencyMs != null -> singboxLatencyColor(
                            profile.latencyMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        )
                        profile.probeFailed -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        },
        trailing = {
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                IconButton(
                    onClick = { menuOpen = true }, enabled = profile.pinEnabled,
                    modifier = Modifier.size(36.dp).testTag("singbox-profile-menu-${profile.id}"),
                ) {
                    Icon(Icons.Default.MoreVert, contentDescription = labels.groupSettings)
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(text = { Text(if (profile.pinned) labels.unpin else labels.pin) }, onClick = {
                        menuOpen = false
                        actions.pinProfile(profile.id, !profile.pinned)
                    })
                }
            }
        },
    )
}

@Composable
private fun SingboxMainMenu(state: SingboxMainState, labels: SingboxMainLabels, actions: SingboxMainActions) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(40.dp).testTag("singbox_more_button")) {
            Icon(Icons.Default.MoreVert, contentDescription = labels.groupSettings)
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            val missing = state.missingPinnedProfileId
            val profile = state.groups.asSequence().flatMap { it.profiles.asSequence() }.firstOrNull { it.selected }
            val pinId = missing ?: profile?.id
            if (pinId != null) {
                val unpin = missing != null || profile?.pinned == true
                DropdownMenuItem(
                    text = { Text(if (unpin) labels.unpin else labels.pin) },
                    enabled = if (missing != null) state.unpinMissingEnabled else profile?.pinEnabled == true,
                    onClick = {
                        menuOpen = false
                        actions.pinProfile(pinId, !unpin)
                    },
                )
            }
            DropdownMenuItem(
                modifier = Modifier.testTag("singbox-menu-auto"),
                text = { Text(labels.autoTitle) }, enabled = state.autoEnabled,
                onClick = {
                    menuOpen = false
                    actions.selectAuto()
                },
            )
            state.menuActions.forEach { action ->
                DropdownMenuItem(text = { Text(action.label) }, enabled = action.enabled, onClick = {
                    menuOpen = false
                    actions.menuAction(action.id)
                })
            }
        }
    }
}
