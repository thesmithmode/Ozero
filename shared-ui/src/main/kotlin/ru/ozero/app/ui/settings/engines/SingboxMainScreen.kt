package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

const val SINGBOX_BYEDPI_CHAIN_LABEL = "Sing-box → ByeDPI"

@Suppress("CognitiveComplexMethod", "NestedBlockDepth")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SingboxMainScreen(
    state: SingboxMainState,
    labels: SingboxMainLabels,
    actions: SingboxMainActions,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    extraDialogs: @Composable () -> Unit = {},
) {
    SingboxMainDialogs(state, labels, actions, extraDialogs) { dialogs ->
        Scaffold(modifier = modifier, topBar = {
            SingboxMainTopBar(state, labels, actions, dialogs.probe)
        }, snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
            SingboxSettingsContent(
                modifier = (state.listTag?.let { Modifier.testTag(it) } ?: Modifier)
                    .padding(padding).padding(horizontal = 16.dp),
                listState = listState,
                leading = { Spacer(Modifier.height(8.dp)) },
                autoSelection = { SingboxMainAutoSelection(state, labels, actions) },
                chain = { SingboxMainChain(state, labels, actions, dialogs.addChain, dialogs.setAddChain) },
                groups = {
                    state.groups.forEach { group ->
                        item(key = "subscription:${group.id}") {
                            Column(modifier = group.testTag?.let { Modifier.testTag(it) } ?: Modifier) {
                                SingboxMainGroupItem(
                                    group, labels, actions, state.canCancelRefresh,
                                    renderProfiles = !state.virtualizeProfiles,
                                    onDelete = { dialogs.delete(group) }, onCountries = { dialogs.countries(group) },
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
                                item(key = "subscription-spacing:${group.id}") { Spacer(Modifier.height(4.dp)) }
                            }
                        }
                    }
                }, trailing = { Spacer(Modifier.height(24.dp)) },
            )
        }
    }
}

private class SingboxMainDialogActions(
    val delete: (SingboxMainGroup) -> Unit,
    val countries: (SingboxMainGroup) -> Unit,
    val probe: () -> Unit,
    val addChain: Boolean,
    val setAddChain: (Boolean) -> Unit,
)

@Composable
private fun SingboxMainDialogs(
    state: SingboxMainState, labels: SingboxMainLabels, actions: SingboxMainActions,
    extraDialogs: @Composable () -> Unit, content: @Composable (SingboxMainDialogActions) -> Unit,
) {
    var deleting by remember { mutableStateOf<SingboxMainGroup?>(null) }
    var countryGroup by remember { mutableStateOf<String?>(null) }
    var countryDraft by remember { mutableStateOf<Set<String>>(emptySet()) }
    var countryGeneration by remember { mutableStateOf(0L) }
    var countrySaving by remember { mutableStateOf(false) }
    SingboxCountryDialog(
        state, labels, countryGroup, { countryDraft },
        onDismiss = {
            countryGeneration++
            countryGroup = null
            countryDraft = emptySet()
        },
        saving = countrySaving,
        onSave = { id, draft ->
            if (!countrySaving) {
                val generation = countryGeneration
                countrySaving = true
                actions.setExcludedCountries(id, draft) { saved ->
                    countrySaving = false
                    if (generation == countryGeneration && countryGroup == id) {
                        if (saved && countryDraft == draft) {
                            countryGeneration++
                            countryGroup = null
                            countryDraft = emptySet()
                        }
                    }
                }
            }
        },
    ) { countryDraft = it }
    var confirmProbe by remember { mutableStateOf(false) }
    var addChain by remember { mutableStateOf(false) }
    SingboxInsecureDialog(state, labels, actions)
    SingboxDeleteGroupDialog(state, labels, actions, deleting) { deleting = null }
    SingboxProbeDialog(confirmProbe, state.canStartBulkProbe, labels, actions) { confirmProbe = false }
    SingboxAddGroupDialog(state, labels, actions)
    if (state.showManualLinks) {
        SingboxManualLinksDialog(state, labels, actions)
    }
    extraDialogs()
    content(
        SingboxMainDialogActions(
            delete = { deleting = it },
            countries = { group ->
                if (!countrySaving) {
                    countryGeneration++
                    countryDraft = group.excludedCountries
                    countryGroup = group.id
                }
            },
            probe = { confirmProbe = true },
            addChain = addChain,
            setAddChain = { addChain = it },
        ),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SingboxMainTopBar(
    state: SingboxMainState, labels: SingboxMainLabels, actions: SingboxMainActions, onProbe: () -> Unit,
) {
    TopAppBar(title = {
        Text(AnnotatedString(labels.title), modifier = Modifier.testTag("singbox_title"))
    }, navigationIcon = {
        IconButton(onClick = actions.back, modifier = Modifier.testTag("singbox_back_button")) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
        }
    }, actions = {
        SingboxMainTopActions(state, labels, actions, onProbe)
    })
}

@Suppress("CognitiveComplexMethod", "NestedBlockDepth")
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
            SingboxMainGroupRefresh(group, labels, actions, canCancelRefresh)
            IconButton(
                onClick = onDelete, enabled = group.deleteEnabled,
                modifier = Modifier.size(36.dp).testTag("singbox_delete_group_${group.id}"),
            ) {
                Icon(Icons.Default.Delete, contentDescription = labels.delete)
            }
            var expanded by remember { mutableStateOf(false) }
            SingboxGroupMenu(group, labels, actions, expanded, { expanded = it }, onCountries)
        }
        TextButton(
            onClick = { actions.selectAutoGroup(group.id) }, enabled = group.policyEnabled,
            modifier = Modifier.padding(start = 28.dp).testTag("singbox-group-auto-${group.id}")
                .semantics { selected = group.autoSelected },
        ) {
            RadioButton(selected = group.autoSelected, onClick = null, enabled = group.policyEnabled)
            Text(labels.groupAuto)
        }
        SingboxMainGroupProfiles(group, labels, actions, renderProfiles)
    }
}

@Composable
private fun SingboxMainGroupRefresh(
    group: SingboxMainGroup, labels: SingboxMainLabels, actions: SingboxMainActions, canCancelRefresh: Boolean,
) {
    if (group.refreshing || group.pinging) {
        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        if (!group.refreshing || canCancelRefresh) {
            IconButton(
                onClick = if (group.refreshing) actions.cancelRefresh else actions.cancelPing,
                modifier = Modifier.size(36.dp).testTag("singbox-group-cancel-${group.id}"),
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
}

@Composable
private fun SingboxMainGroupProfiles(
    group: SingboxMainGroup, labels: SingboxMainLabels, actions: SingboxMainActions, renderProfiles: Boolean,
) {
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
