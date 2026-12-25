package ru.ozero.desktop

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.logs.LogFilterOption
import ru.ozero.app.ui.logs.LogFooterActions
import ru.ozero.app.ui.logs.LogFooterState
import ru.ozero.app.ui.logs.SharedLogFilterRow
import ru.ozero.app.ui.logs.SharedLogFooter
import ru.ozero.app.ui.logs.SharedLogPanel
import ru.ozero.desktop.settings.desktopLogColors
import ru.ozero.desktop.settings.DesktopLogExport
import ru.ozero.desktop.settings.DesktopLogEntry
import ru.ozero.desktop.settings.DesktopLogEntryRow
import ru.ozero.desktop.settings.DesktopLogFilter
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.settings.desktopString

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DesktopLogsScreen(
    modifier: Modifier = Modifier,
    entries: List<String>,
    error: String?,
    actionMessage: String?,
    logLocation: String,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
    onCopy: (String) -> Unit,
    onExport: (String) -> Unit,
) {
    var selectedComponent by remember { mutableStateOf(DesktopLogFilter.ALL) }
    var selectedLevel by remember { mutableStateOf(DesktopLogFilter.ALL) }
    var showClearConfirmation by remember { mutableStateOf(false) }
    val components = remember(entries) { DesktopLogFilter.components(entries) }
    if (selectedComponent !in components) selectedComponent = DesktopLogFilter.ALL
    val filteredEntries = remember(entries, selectedComponent, selectedLevel) {
        DesktopLogFilter.filter(entries, selectedComponent, selectedLevel)
    }
    val listState = rememberLazyListState()
    LaunchedEffect(filteredEntries.size) {
        if (filteredEntries.isNotEmpty()) listState.animateScrollToItem(filteredEntries.lastIndex)
    }
    Column(modifier = modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            Text(
                desktopString("desktop_logs_file", logLocation),
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                softWrap = false,
                maxLines = 1,
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
            ) {
                TextButton(onClick = onRefresh) { Text(desktopString("ip_card_refresh")) }
                TextButton(
                    onClick = { onCopy(DesktopLogExport.sanitize(entries.joinToString("\n") { it })) },
                    enabled = entries.isNotEmpty(),
                ) { Text(desktopString("desktop_logs_copy_all")) }
                TextButton(
                    onClick = {
                        onCopy(DesktopLogExport.sanitize(filteredEntries.joinToString("\n") { it.source }))
                    },
                    enabled = filteredEntries.isNotEmpty(),
                ) { Text(desktopString("logs_copy")) }
            }
        }
        error?.let { InfoCard(it) }
        DesktopLogFilterRow(
            components,
            selectedComponent,
            modifier = Modifier.padding(vertical = 4.dp),
            onSelect = { selectedComponent = it },
        )
        DesktopLogFilterRow(
            listOf(DesktopLogFilter.ALL, "INFO", "WARN", "ERROR"),
            selectedLevel,
            modifier = Modifier.padding(bottom = 6.dp),
            displayLevelLabels = true,
            onSelect = { selectedLevel = it },
        )
        DesktopLogList(
            filteredEntries = filteredEntries,
            listState = listState,
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
        )
        SharedLogFooter(
            state = LogFooterState(
                count = "${filteredEntries.size} / ${entries.size}",
                exportLabel = desktopString("logs_export"),
                clearLabel = desktopString("logs_clear_cd"),
                exportEnabled = filteredEntries.isNotEmpty(),
                clearEnabled = entries.isNotEmpty(),
            ),
            actions = LogFooterActions(
                onExport = {
                    val content = filteredEntries.joinToString(separator = "\n", postfix = "\n") { it.source }
                    onExport(DesktopLogExport.sanitize(content))
                },
                onClear = { showClearConfirmation = true },
            ),
            colors = desktopLogColors(),
            dangerColor = OzeroDesktopPalette.StateDanger,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        actionMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2) }
    }
    if (showClearConfirmation) {
        AlertDialog(
            onDismissRequest = { showClearConfirmation = false },
            title = { Text(desktopString("desktop_logs_clear_title")) },
            text = { Text(desktopString("desktop_logs_clear_message")) },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirmation = false
                    onClear()
                }) { Text(desktopString("desktop_logs_clear_confirm")) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirmation = false }) { Text(desktopString("backup_cancel")) }
            },
        )
    }
}

@Composable
private fun DesktopLogList(
    filteredEntries: List<DesktopLogEntry>,
    listState: LazyListState,
    modifier: Modifier,
) {
    SharedLogPanel(colors = desktopLogColors(), modifier = modifier) {
        if (filteredEntries.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    desktopString("desktop_logs_no_filtered"),
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text3,
                    fontFamily = FontFamily.Monospace,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                itemsIndexed(filteredEntries, key = { index, item ->
                    "${item.timestamp}-$index-${item.component}"
                }) { _, entry ->
                    DesktopLogEntryRow(
                        timestamp = entry.timestamp,
                        component = entry.component,
                        level = entry.level,
                        message = entry.message,
                    )
                }
            }
        }
    }
}

@Composable
private fun DesktopLogFilterRow(
    items: List<String>,
    selected: String,
    modifier: Modifier = Modifier,
    displayLevelLabels: Boolean = false,
    onSelect: (String) -> Unit,
) {
    val language = LocalDesktopLanguageTag.current
    SharedLogFilterRow(
        items = items.map { item ->
            LogFilterOption(
                key = item,
                label = if (displayLevelLabels || item == DesktopLogFilter.ALL) {
                    DesktopLogFilter.levelFilterLabel(item, language)
                } else {
                    item
                },
            )
        },
        selected = selected,
        colors = desktopLogColors(),
        onPick = onSelect,
        modifier = modifier,
        wrap = displayLevelLabels,
    )
}
