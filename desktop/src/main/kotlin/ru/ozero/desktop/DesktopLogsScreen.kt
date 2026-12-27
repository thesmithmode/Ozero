package ru.ozero.desktop

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.logs.LogFilterOption
import ru.ozero.app.ui.logs.LogFooterActions
import ru.ozero.app.ui.logs.LogFooterState
import ru.ozero.app.ui.logs.SharedLogFooter
import ru.ozero.app.ui.logs.SharedLogsActions
import ru.ozero.app.ui.logs.SharedLogsScreen
import ru.ozero.app.ui.logs.SharedLogsState
import ru.ozero.desktop.settings.DesktopLogEntryRow
import ru.ozero.desktop.settings.DesktopLogExport
import ru.ozero.desktop.settings.DesktopLogFilter
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.settings.desktopLogColors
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
    onBack: () -> Unit = {},
) {
    var selectedComponent by remember { mutableStateOf(DesktopLogFilter.ALL) }
    var selectedLevel by remember { mutableStateOf(DesktopLogFilter.ALL) }
    var showClearConfirmation by remember { mutableStateOf(false) }
    val components = remember(entries) { DesktopLogFilter.components(entries) }
    if (selectedComponent !in components) selectedComponent = DesktopLogFilter.ALL
    val filteredEntries = remember(entries, selectedComponent, selectedLevel) {
        DesktopLogFilter.filter(entries, selectedComponent, selectedLevel)
    }
    val language = LocalDesktopLanguageTag.current
    SharedLogsScreen(
        title = desktopString("logs_title"),
        onBack = onBack,
        backDescription = desktopString("logs_back_cd"),
        state = SharedLogsState(
            entries = filteredEntries,
            components = components.map { item ->
                LogFilterOption(
                    item,
                    if (item == DesktopLogFilter.ALL) DesktopLogFilter.levelFilterLabel(item, language) else item,
                )
            },
            selectedComponent = selectedComponent,
            levels = listOf(DesktopLogFilter.ALL, "INFO", "WARN", "ERROR").map {
                LogFilterOption(it, DesktopLogFilter.levelFilterLabel(it, language))
            },
            selectedLevel = selectedLevel,
            emptyLabel = desktopString("desktop_logs_no_filtered"),
        ),
        actions = SharedLogsActions({ selectedComponent = it }, { selectedLevel = it }),
        colors = desktopLogColors(),
        emptyColor = OzeroDesktopPalette.Text3,
        key = { index, item -> "${item.timestamp}-$index-${item.component}" },
        modifier = modifier,
        header = {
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
        },
        footer = {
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
            actionMessage?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
            }
        },
        row = { entry ->
            DesktopLogEntryRow(
                timestamp = entry.timestamp,
                component = entry.component,
                level = entry.level,
                message = entry.message,
            )
        },
    )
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
