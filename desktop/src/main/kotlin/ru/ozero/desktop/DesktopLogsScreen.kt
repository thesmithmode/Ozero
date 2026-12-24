package ru.ozero.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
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
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${filteredEntries.size} / ${entries.size}",
                modifier = Modifier.weight(1f),
                color = OzeroDesktopPalette.Text3,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
            )
            TextButton(
                onClick = {
                    val content = filteredEntries.joinToString(
                        separator = "\n",
                        postfix = "\n",
                    ) { it.source }
                    onExport(DesktopLogExport.sanitize(content))
                },
                enabled = filteredEntries.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    desktopString("logs_export"),
                    style = MaterialTheme.typography.labelSmall,
                    color = OzeroDesktopPalette.Text2,
                )
            }
            TextButton(
                onClick = { showClearConfirmation = true },
                enabled = entries.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    desktopString("logs_clear_cd"),
                    style = MaterialTheme.typography.labelSmall,
                    color = OzeroDesktopPalette.StateDanger,
                )
            }
        }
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
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (OzeroDesktopPalette === DesktopPalette.Dark) {
                Color(0xFF04091A)
            } else {
                OzeroDesktopPalette.Ink2
            },
        ),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DesktopLogFilterRow(
    items: List<String>,
    selected: String,
    modifier: Modifier = Modifier,
    displayLevelLabels: Boolean = false,
    onSelect: (String) -> Unit,
) {
    // Only the component list can grow without bound. Keep all four severity filters visible.
    val scroll = if (displayLevelLabels) Modifier else Modifier.horizontalScroll(rememberScrollState())
    FlowRow(
        modifier = modifier.fillMaxWidth().then(scroll).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items.forEach { item ->
            val shape = RoundedCornerShape(8.dp)
            val active = item == selected
            Box(
                modifier = Modifier
                    .clip(shape)
                    .background(if (active) OzeroDesktopPalette.StateConnected else Color.Transparent, shape)
                    .then(if (active) Modifier else Modifier.border(1.dp, OzeroDesktopPalette.GlassEdge, shape))
                    .clickable { onSelect(item) }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    if (displayLevelLabels || item == DesktopLogFilter.ALL) {
                        DesktopLogFilter.levelFilterLabel(item, LocalDesktopLanguageTag.current)
                    } else {
                        item
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (active) OzeroDesktopPalette.Ink else OzeroDesktopPalette.Text2,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}
