package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal data class SingboxAdvancedLabels(
    val title: String, val sort: String, val latency: String, val name: String,
    val dns: String, val dnsSummary: String, val timeout: String,
    val timeoutValue: @Composable (Int) -> String, val timeoutHint: String,
    val actions: String, val ping: String, val refresh: String,
    val subscriptions: String, val restoreHint: String, val restore: String,
    val restoreTitle: String, val restoreConfirm: String, val cancel: String,
)

internal data class SingboxAdvancedState(
    val sortByName: Boolean, val dnsPresetId: String, val dnsOptions: List<Pair<String, String>>,
    val timeoutSeconds: Int, val canEdit: Boolean, val canPing: Boolean, val canRefresh: Boolean,
    val restoring: Boolean = false, val commitTimeoutOnRelease: Boolean = false,
    val canRestore: Boolean = canEdit,
    val menuActions: List<SingboxMainMenuAction> = emptyList(),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SingboxAdvancedScreen(
    state: SingboxAdvancedState,
    labels: SingboxAdvancedLabels,
    onBack: () -> Unit,
    onSort: (Boolean) -> Unit,
    onDns: (String) -> Unit,
    onTimeout: (Int) -> Unit,
    onPing: () -> Unit,
    onRefresh: () -> Unit,
    onRestore: () -> Unit,
    modifier: Modifier = Modifier,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    onMenuAction: (String) -> Unit = {},
    extraDialogs: @Composable () -> Unit = {},
) {
    var showRestore by remember { mutableStateOf(false) }
    var timeout by remember(state.timeoutSeconds) { mutableIntStateOf(state.timeoutSeconds) }
    if (showRestore) {
        SingboxRestoreDialog(labels, state.canRestore, onRestore) { showRestore = false }
    }
    extraDialogs()
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(labels.title) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("singbox_advanced_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, null)
                    }
                },
                actions = {
                    SingboxAdvancedMenu(state.menuActions, labels.actions, onMenuAction)
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        SingboxAdvancedContent(
            modifier = Modifier.padding(padding),
            sort = {
                SingboxAdvancedSort(state, labels, onSort)
            },
            dns = {
                SingboxAdvancedDnsSection(
                    labels.dns, labels.dnsSummary, state.dnsOptions,
                    state.dnsPresetId, state.canEdit, onDns,
                )
            },
            probeTimeout = {
                SingboxProbeTimeoutSection(
                    timeout, labels.timeout, labels.timeoutValue(timeout), labels.timeoutHint,
                    state.canEdit, onChange = {
                        timeout = it
                        if (!state.commitTimeoutOnRelease) onTimeout(it)
                    }, onChangeFinished = { if (state.commitTimeoutOnRelease) onTimeout(timeout) },
                )
            },
            actions = {
                SingboxAdvancedButtons(state, labels, onPing, onRefresh)
            },
            subscriptions = {
                SingboxAdvancedSubscriptions(state, labels) { showRestore = true }
            },
        )
    }
}

@Composable
private fun SingboxAdvancedSort(
    state: SingboxAdvancedState, labels: SingboxAdvancedLabels, onSort: (Boolean) -> Unit,
) {
    Text(labels.sort, style = MaterialTheme.typography.labelLarge)
    Spacer(Modifier.height(4.dp))
    listOf(false to labels.latency, true to labels.name).forEach { (byName, label) ->
        SingboxSortChoice(
            label, state.sortByName == byName, state.canEdit,
            Modifier.testTag("singbox-sort-" + if (byName) "name" else "latency")
                .clickable(enabled = state.canEdit) { onSort(byName) },
        )
    }
}

@Composable
private fun SingboxAdvancedButtons(
    state: SingboxAdvancedState, labels: SingboxAdvancedLabels, onPing: () -> Unit, onRefresh: () -> Unit,
) {
    Text(labels.actions, style = MaterialTheme.typography.labelLarge)
    Spacer(Modifier.height(8.dp))
    Button(
        onClick = onPing,
        enabled = state.canPing,
        modifier = Modifier.fillMaxWidth().testTag("singbox_adv_ping_all"),
    ) { Text(labels.ping) }
    Spacer(Modifier.height(8.dp))
    Button(
        onClick = onRefresh, enabled = state.canRefresh,
        modifier = Modifier.fillMaxWidth().testTag("singbox_adv_refresh_all"),
    ) { Text(labels.refresh) }
}

@Composable
private fun SingboxAdvancedSubscriptions(
    state: SingboxAdvancedState, labels: SingboxAdvancedLabels, onShowRestore: () -> Unit,
) {
    Text(labels.subscriptions, style = MaterialTheme.typography.labelLarge)
    Spacer(Modifier.height(4.dp))
    Text(
        labels.restoreHint, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    Button(
        onClick = onShowRestore, enabled = state.canRestore && !state.restoring,
        modifier = Modifier.fillMaxWidth().testTag("singbox_restore_defaults_button"),
    ) {
        if (state.restoring) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp), strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(labels.restore)
    }
}

@Composable
private fun SingboxAdvancedMenu(
    menuActions: List<SingboxMainMenuAction>, actionsLabel: String, onMenuAction: (String) -> Unit,
) {
    if (menuActions.isNotEmpty()) {
        var expanded by remember { mutableStateOf(false) }
        Box {
            IconButton(
                onClick = { expanded = true },
                modifier = Modifier.testTag("singbox_advanced_more_button"),
            ) { Icon(Icons.Default.MoreVert, contentDescription = actionsLabel) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                menuActions.forEach { action ->
                    DropdownMenuItem(
                        text = { Text(action.label) }, enabled = action.enabled,
                        onClick = {
                            expanded = false
                            onMenuAction(action.id)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SingboxRestoreDialog(
    labels: SingboxAdvancedLabels, canRestore: Boolean, onRestore: () -> Unit, onDismiss: () -> Unit,
) {
    AlertDialog(
        modifier = LocalSingboxDialogPresentation.current.modifier,
        properties = LocalSingboxDialogPresentation.current.properties,
        onDismissRequest = onDismiss,
        title = { Text(labels.restoreTitle) },
        text = { Text(labels.restoreConfirm) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onRestore()
            }, enabled = canRestore) { Text(labels.restore) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(labels.cancel) } },
    )
}
