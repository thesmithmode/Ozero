package ru.ozero.app.ui.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.util.Calendar
import ru.ozero.app.ui.theme.OzeroPalette

internal data class SharedLogsState<T>(
    val entries: List<T>,
    val components: List<LogFilterOption>,
    val selectedComponent: String,
    val levels: List<LogFilterOption>,
    val selectedLevel: String,
    val emptyLabel: String,
)

internal data class SharedLogsActions(
    val onComponent: (String) -> Unit,
    val onLevel: (String) -> Unit,
    val onCopy: (String) -> Unit,
    val onShare: (String) -> Unit,
    val onClear: () -> Unit,
)

internal data class SharedLogsLabels(
    val title: String,
    val back: String,
    val copy: String,
    val share: String,
    val clear: String,
    val export: String,
    val count: String,
)

internal data class SharedLogsEntry(
    val timestamp: String,
    val component: String,
    val level: String,
    val message: String,
    val tag: String? = null,
)

private val exportLevels = listOf("TRACE", "DEBUG", "INFO", "WARN", "ERROR")
private fun levelHint(level: String): String = when (level) {
    "TRACE" -> "+ debug, info, warn, error"
    "DEBUG" -> "+ info, warn, error"
    "INFO" -> "+ warn, error"
    "WARN" -> "+ error"
    else -> ""
}
private fun levelColor(level: String): Color = when (level) {
    "ERROR" -> OzeroPalette.StateDanger
    "WARN" -> OzeroPalette.Amber
    "INFO" -> OzeroPalette.Aqua
    else -> OzeroPalette.Text3
}
private val logColors = LogVisualColors(
    OzeroPalette.StateConnected, OzeroPalette.Ink, OzeroPalette.Text2, OzeroPalette.GlassEdge,
    OzeroPalette.Text3, OzeroPalette.Violet, OzeroPalette.Text, Color(0xFF04091A),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T> SharedLogsScreen(
    labels: SharedLogsLabels,
    onBack: () -> Unit,
    state: SharedLogsState<T>,
    actions: SharedLogsActions,
    key: (Int, T) -> Any,
    present: (T) -> SharedLogsEntry,
    modifier: Modifier = Modifier,
    feedback: String? = null,
) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(feedback) { if (feedback != null) snackbar.showSnackbar(feedback) }
    var menu by remember { mutableStateOf<String?>(null) }
    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = { LogsTopBar(labels, onBack, actions, menu) { menu = it } },
    ) { padding ->
        LogsBody(state, actions, labels, key, present, padding) { menu = "share" }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogsTopBar(
    labels: SharedLogsLabels,
    onBack: () -> Unit,
    actions: SharedLogsActions,
    menu: String?,
    setMenu: (String?) -> Unit,
) {
    TopAppBar(
        title = { Text(labels.title) },
        navigationIcon = {
            IconButton(onClick = onBack, modifier = Modifier.testTag("logs_back")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = labels.back)
            }
        },
        actions = {
            Box {
                TextButton(onClick = { setMenu("copy") }, modifier = Modifier.testTag("logs_copy_menu")) {
                    Text(labels.copy)
                }
                LogExportMenu(menu == "copy", "copy", { setMenu(null) }) {
                    setMenu(null)
                    actions.onCopy(it)
                }
            }
            Box {
                IconButton(onClick = { setMenu("share") }, modifier = Modifier.testTag("logs_share_menu")) {
                    Icon(Icons.Default.Share, contentDescription = labels.share)
                }
                LogExportMenu(menu == "share", "share", { setMenu(null) }) {
                    setMenu(null)
                    actions.onShare(it)
                }
            }
            IconButton(onClick = actions.onClear, modifier = Modifier.testTag("logs_clear_top")) {
                Icon(Icons.Default.Delete, contentDescription = labels.clear)
            }
        },
    )
}

@Composable
private fun <T> LogsBody(
    state: SharedLogsState<T>,
    actions: SharedLogsActions,
    labels: SharedLogsLabels,
    key: (Int, T) -> Any,
    present: (T) -> SharedLogsEntry,
    padding: PaddingValues,
    onShare: () -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(state.entries.size) {
        if (state.entries.isNotEmpty()) listState.animateScrollToItem(state.entries.lastIndex)
    }
    Column(Modifier.fillMaxSize().padding(padding)) {
        SharedLogFilterRow(
            state.components, state.selectedComponent, logColors, actions.onComponent,
            Modifier.padding(vertical = 4.dp),
        )
        BoxWithConstraints {
            SharedLogFilterRow(
                state.levels, state.selectedLevel, logColors, actions.onLevel,
                Modifier.padding(bottom = 6.dp), wrap = maxWidth >= 160.dp * LocalDensity.current.fontScale,
            )
        }
        LogsPanel(state, key, present, listState, Modifier.weight(1f))
        LogsFooter(labels, actions.onClear, onShare)
    }
}

@Composable
private fun <T> LogsPanel(
    state: SharedLogsState<T>,
    key: (Int, T) -> Any,
    present: (T) -> SharedLogsEntry,
    listState: LazyListState,
    modifier: Modifier,
) {
    SharedLogPanel(logColors, modifier.padding(horizontal = 12.dp)) {
        if (state.entries.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    state.emptyLabel, style = MaterialTheme.typography.bodySmall,
                    color = OzeroPalette.Text3, fontFamily = FontFamily.Monospace,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                itemsIndexed(state.entries, key = key) { _, value ->
                    val entry = present(value)
                    val entryModifier = if (entry.tag != null) Modifier.testTag(entry.tag) else Modifier
                    SharedLogEntryRow(
                        entry = LogEntryPresentation(
                            entry.timestamp, entry.component.take(12),
                            entry.level.take(5), levelColor(entry.level), entry.message,
                        ),
                        layout = LogEntryLayout(
                            LocalDensity.current.fontScale > 1f, false,
                            72.dp, 80.dp, 40.dp, 2, 4, 1,
                        ),
                        colors = logColors,
                        modifier = entryModifier,
                    )
                }
            }
        }
    }
}

@Composable
private fun LogsFooter(labels: SharedLogsLabels, onClear: () -> Unit, onShare: () -> Unit) {
    Row(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            labels.count,
            style = MaterialTheme.typography.labelSmall,
            color = OzeroPalette.Text3,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = onShare,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            modifier = Modifier.testTag("logs_export_footer"),
        ) {
            Text(labels.export, style = MaterialTheme.typography.labelSmall, color = OzeroPalette.Text2)
        }
        TextButton(
            onClick = onClear,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            modifier = Modifier.testTag("logs_clear_footer"),
        ) {
            Text(labels.clear, style = MaterialTheme.typography.labelSmall, color = OzeroPalette.StateDanger)
        }
    }
}

@Composable
private fun LogExportMenu(
    expanded: Boolean,
    kind: String,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        exportLevels.forEach { level ->
            DropdownMenuItem(
                modifier = Modifier.testTag("logs_${kind}_level_$level"),
                text = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            level, color = levelColor(level), fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(levelHint(level), color = OzeroPalette.Text3, style = MaterialTheme.typography.labelSmall)
                    }
                },
                onClick = { onPick(level) },
            )
        }
    }
}

internal fun formatLogTime(timestampMs: Long): String {
    val cal = Calendar.getInstance()
    cal.timeInMillis = timestampMs
    return "%02d:%02d:%02d.%03d".format(
        cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE),
        cal.get(Calendar.SECOND), cal.get(Calendar.MILLISECOND),
    )
}
