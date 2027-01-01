package ru.ozero.app.ui.settings.engines

import ru.ozero.app.ui.settings.SettingsToggle
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp

internal val LocalImportMenuLabelWidth = staticCompositionLocalOf<((TextLayoutResult) -> Int)?> { null }

@Composable
private fun ImportMenuLabel(label: String) {
    val platformWidth = LocalImportMenuLabelWidth.current
    if (platformWidth == null) {
        Text(label)
        return
    }
    val style = LocalTextStyle.current
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val minimum = remember(label, style, measurer, density, platformWidth) {
        val layout = measurer.measure(label, style, softWrap = false)
        with(density) { platformWidth(layout).toDp() }
    }
    Text(label, Modifier.widthIn(min = minimum))
}

@Composable
internal fun SingboxMainTopActions(
    state: SingboxMainState, labels: SingboxMainLabels, actions: SingboxMainActions, onProbe: () -> Unit,
) {
    Box {
        IconButton(
            onClick = { actions.showAddMenu(true) }, enabled = state.addEnabled,
            modifier = Modifier.size(40.dp).testTag("singbox_add_button"),
        ) {
            Icon(Icons.Default.Add, contentDescription = labels.addMenu)
        }
        DropdownMenu(expanded = state.showAddMenu, onDismissRequest = { actions.showAddMenu(false) }) {
            DropdownMenuItem(
                text = { ImportMenuLabel(labels.addSubscription) }, enabled = state.addSubscriptionEnabled, onClick = {
                    actions.showAddMenu(false)
                    actions.showAddGroup(true)
                },
            )
            DropdownMenuItem(
                text = { ImportMenuLabel(labels.addManual) }, enabled = state.manualLinksEnabled,
                onClick = { actions.showManualLinks(true) },
            )
            DropdownMenuItem(text = { ImportMenuLabel(labels.addFile) }, enabled = state.importFileEnabled, onClick = {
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
            onClick = onProbe,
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
    IconButton(
        onClick = actions.openAdvanced,
        modifier = Modifier.testTag("singbox_advanced_settings_button"),
    ) {
        Icon(Icons.Default.Settings, contentDescription = labels.groupSettings)
    }
}

@Composable
internal fun SingboxMainAutoSelection(
    state: SingboxMainState, labels: SingboxMainLabels, actions: SingboxMainActions,
) {
    if (state.groups.isNotEmpty()) {
        SingboxAutoSelectionRow(
            state.autoSelected, state.autoEnabled, labels.autoTitle,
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
        HorizontalDivider(modifier = Modifier.testTag("singbox_auto_divider"))
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
internal fun SingboxMainChain(
    state: SingboxMainState, labels: SingboxMainLabels, actions: SingboxMainActions,
    addChain: Boolean, onAddChainChange: (Boolean) -> Unit,
) {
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
                labels.chainTitle, labels.chainEmpty.takeIf { state.chain.isEmpty() },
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
                onClick = { onAddChainChange(true) },
                enabled = state.chainEnabled && state.chainAddable.any { it.enabled },
                modifier = Modifier.testTag("singbox_chain_add"),
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(labels.chainAdd)
            }
            if (addChain) SingboxChainAddDialog(state, labels, actions, onAddChainChange)
        }
        Spacer(Modifier.height(8.dp))
        HorizontalDivider()
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun SingboxChainAddDialog(
    state: SingboxMainState, labels: SingboxMainLabels, actions: SingboxMainActions,
    onAddChainChange: (Boolean) -> Unit,
) {
    AlertDialog(
        modifier = LocalSingboxDialogPresentation.current.modifier,
        properties = LocalSingboxDialogPresentation.current.properties,
        onDismissRequest = { onAddChainChange(false) }, title = { Text(labels.chainAdd) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                items(state.chainAddable, key = { it.id }) { entry ->
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .testTag("singbox_chain_choice_${entry.id}")
                            .clickable(enabled = state.chainEnabled && entry.enabled) {
                                if (state.chainEnabled && entry.enabled) {
                                    onAddChainChange(false)
                                    actions.chainAdd(entry.id)
                                }
                            }.padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(entry.name, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }, confirmButton = {}, dismissButton = {
            TextButton(onClick = { onAddChainChange(false) }) { Text(labels.cancel) }
        },
    )
}

@Composable
internal fun SingboxGroupMenu(
    group: SingboxMainGroup, labels: SingboxMainLabels, actions: SingboxMainActions,
    expanded: Boolean, onExpandedChange: (Boolean) -> Unit, onCountries: () -> Unit,
) {
    Box {
        IconButton(
            onClick = { onExpandedChange(true) },
            modifier = (group.menuTag?.let { Modifier.testTag(it) } ?: Modifier).size(36.dp),
        ) {
            Icon(Icons.Default.MoreVert, contentDescription = labels.groupSettings)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { onExpandedChange(false) }) {
            DropdownMenuItem(
                text = { Text(labels.excluded) }, enabled = group.policyEnabled,
                onClick = {
                    onExpandedChange(false)
                    onCountries()
                },
            )
            group.extraActions.forEach { action ->
                DropdownMenuItem(text = { Text(action.label) }, enabled = action.enabled, onClick = {
                    onExpandedChange(false)
                    actions.groupExtra(group.id, action.id)
                })
            }
        }
    }
}
