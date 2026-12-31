package ru.ozero.shared.routingui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

data class RoutingModeOption(
    val id: String,
    val label: String,
    val description: String,
    val enabled: Boolean = true,
)

data class RoutingAppRow(
    val id: String,
    val label: String,
    val detail: String,
    val isSystem: Boolean,
    val selected: Boolean,
    val icon: ImageBitmap? = null,
    val iconRevision: Int = 0,
)

data class RoutingPlatformField(
    val id: String,
    val label: String,
    val value: String,
    val description: String,
    val enabled: Boolean,
    val onValueChange: (String) -> Unit = {},
)

data class SplitTunnelContentLabels(
    val search: String,
    val noApps: String,
    val systemApp: String,
    val disabled: String,
    val unavailable: String,
    val selected: String,
    val available: String,
    val unavailableMode: String,
)

data class SplitTunnelPresentation(
    val showClearAll: Boolean = false,
    val clearAllLabel: String = "Clear all",
    val selectedModeDescription: String? = null,
    val modePresentation: RoutingModePresentation = RoutingModePresentation.Segmented,
    val showSelectedModeDescription: Boolean = true,
    val platformFields: List<RoutingPlatformField> = emptyList(),
    val loading: Boolean = false,
)

object SplitTunnelContentTags {
    const val SCREEN = "split_tunnel_screen"
    const val BACK = "split_tunnel_back"
    const val MODE_SEGMENT_PREFIX = "split_tunnel_mode_"
    const val SEARCH = "split_tunnel_search"
    const val APPS_LIST = "split_tunnel_apps_list"
    const val APP_ROW_PREFIX = "split_tunnel_app_"
    const val EMPTY = "split_tunnel_empty"
    const val LOADING = "split_tunnel_loading"
    const val MODE_DESCRIPTION = "split_tunnel_mode_description"
    const val SELECTED_COUNT = "split_tunnel_selected_count"
    const val CLEAR_ALL = "split_tunnel_clear_all"
    const val DISABLED_BANNER = "split_tunnel_disabled_banner"
}

enum class RoutingModePresentation {
    Segmented,
    Cards,
}

@Composable
fun SplitTunnelContent(
    options: List<RoutingModeOption>,
    selectedModeId: String,
    query: String,
    apps: List<RoutingAppRow>,
    selectedCount: Int,
    editable: Boolean,
    labels: SplitTunnelContentLabels,
    onModeChange: (String) -> Unit,
    onQueryChange: (String) -> Unit,
    onToggleApp: (String, Boolean) -> Unit,
    onClearAll: () -> Unit = {},
    iconLoader: suspend (String) -> ImageBitmap? = { null },
    presentation: SplitTunnelPresentation = SplitTunnelPresentation(),
    modifier: Modifier = Modifier,
) {
    if (presentation.loading) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(modifier = Modifier.testTag(SplitTunnelContentTags.LOADING))
        }
        return
    }

    val selectedMode = options.firstOrNull { it.id.equals(selectedModeId, ignoreCase = true) }
    Column(modifier = modifier) {
        if (!editable) DisabledBanner(labels.disabled)
        if (presentation.modePresentation == RoutingModePresentation.Segmented) {
            SegmentedModes(options, selectedModeId, editable, onModeChange)
        } else {
            ModeCards(options, selectedModeId, editable, labels, onModeChange)
        }
        if (selectedMode?.id?.lowercase() in setOf("allowlist", "blocklist")) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                label = { Text(labels.search) },
                singleLine = true,
                enabled = editable,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag(SplitTunnelContentTags.SEARCH),
            )
            if (apps.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(24.dp).testTag(SplitTunnelContentTags.EMPTY),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(labels.noApps, style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().testTag(SplitTunnelContentTags.APPS_LIST),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    items(apps, key = { it.id }) { app ->
                        AppRowView(app, labels.systemApp, editable, onToggleApp, iconLoader)
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        } else if (presentation.showSelectedModeDescription) {
            Text(
                text = presentation.selectedModeDescription ?: selectedMode?.description.orEmpty(),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 20.dp)
                    .testTag(SplitTunnelContentTags.MODE_DESCRIPTION),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
            )
        }
        presentation.platformFields.forEach { field ->
            PlatformFieldCard(field, labels.unavailable, editable)
        }
        if (presentation.showClearAll && selectedCount > 0) {
            TextButton(onClick = onClearAll, enabled = editable, modifier = Modifier.align(Alignment.End)) {
                Text(presentation.clearAllLabel)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SegmentedModes(
    options: List<RoutingModeOption>,
    selectedModeId: String,
    editable: Boolean,
    onModeChange: (String) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).height(IntrinsicSize.Min),
    ) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                selected = option.id == selectedModeId,
                onClick = { onModeChange(option.id) },
                enabled = editable && option.enabled,
                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                modifier = Modifier.fillMaxHeight().testTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + option.id),
            ) {
                Text(option.label)
            }
        }
    }
}

@Composable
private fun ModeCards(
    options: List<RoutingModeOption>,
    selectedModeId: String,
    editable: Boolean,
    labels: SplitTunnelContentLabels,
    onModeChange: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        options.forEach { option ->
            Card(
                modifier = Modifier.fillMaxWidth().then(
                    if (editable && option.enabled) Modifier.clickable { onModeChange(option.id) } else Modifier,
                ),
                colors = CardDefaults.cardColors(
                    containerColor = if (option.id == selectedModeId) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                ),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(option.label, style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (option.enabled) {
                            if (option.id == selectedModeId) labels.selected else labels.available
                        } else {
                            labels.unavailableMode
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    Text(option.description, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun DisabledBanner(text: String) {
    Box(
        modifier = Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.3f))
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag(SplitTunnelContentTags.DISABLED_BANNER),
    ) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
    }
}

@Composable
private fun AppRowView(
    app: RoutingAppRow,
    systemAppLabel: String,
    editable: Boolean,
    onToggleApp: (String, Boolean) -> Unit,
    iconLoader: suspend (String) -> ImageBitmap?,
) {
    val loadedIcon = remember(app.id, app.icon, app.iconRevision) { mutableStateOf<ImageBitmap?>(app.icon) }
    LaunchedEffect(app.id, app.icon, app.iconRevision) {
        if (app.icon == null) loadedIcon.value = iconLoader(app.id)
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag(SplitTunnelContentTags.APP_ROW_PREFIX + app.id),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(modifier = Modifier.fillMaxWidth(0.85f), verticalAlignment = Alignment.CenterVertically) {
            if (loadedIcon.value != null) {
                Image(
                    loadedIcon.value!!,
                    contentDescription = null,
                    modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)),
                )
            } else {
                Box(
                    modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("?", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(app.label, style = MaterialTheme.typography.bodyLarge)
                Text(
                    app.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                )
                if (app.isSystem) {
                    Text(
                        systemAppLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
        }
        Checkbox(checked = app.selected, onCheckedChange = { onToggleApp(app.id, it) }, enabled = editable)
    }
}

@Composable
private fun PlatformFieldCard(field: RoutingPlatformField, unavailableLabel: String, editable: Boolean) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 5.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(field.label, style = MaterialTheme.typography.titleSmall)
            Text(field.description, style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = field.value,
                onValueChange = field.onValueChange,
                enabled = editable && field.enabled,
                label = { Text(if (editable && field.enabled) field.label else unavailableLabel) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
