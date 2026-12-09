package ru.ozero.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.sp
import ru.ozero.desktop.settings.DesktopLogExport
import ru.ozero.desktop.settings.DesktopLogEntryRow
import ru.ozero.desktop.settings.DesktopLogFilter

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
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("События VPN и ошибки подключения. Содержимое профилей не записывается.")
        Text("Файл: $logLocation", style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
        error?.let { InfoCard(it) }
        DesktopLogFilterRow(components, selectedComponent, onSelect = { selectedComponent = it })
        DesktopLogFilterRow(
            listOf(DesktopLogFilter.ALL, "INFO", "WARN", "ERROR"),
            selectedLevel,
            displayLevelLabels = true,
            onSelect = { selectedLevel = it },
        )
        Card(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.Ink2),
            border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
        ) {
            if (filteredEntries.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Нет событий для выбранных фильтров.", color = OzeroDesktopPalette.Text3)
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
        Text(
            "${filteredEntries.size} / ${entries.size}",
            color = OzeroDesktopPalette.Text3,
            fontSize = 11.sp,
        )
        OutlinedButton(onClick = onRefresh, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Обновить") }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                modifier = Modifier.weight(1f),
                onClick = {
                    onCopy(DesktopLogExport.sanitize(filteredEntries.joinToString("\n") { it.source }))
                },
                enabled = filteredEntries.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) { Text("Копировать") }
            TextButton(
                modifier = Modifier.weight(1f),
                onClick = {
                    val content = filteredEntries.joinToString(
                        separator = "\n",
                        postfix = "\n",
                    ) { it.source }
                    onExport(DesktopLogExport.sanitize(content))
                },
                enabled = filteredEntries.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) { Text("Экспорт .log") }
            TextButton(
                modifier = Modifier.weight(1f),
                onClick = { showClearConfirmation = true },
                enabled = entries.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) {
                Text("Очистить", color = OzeroDesktopPalette.StateDanger)
            }
        }
        actionMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2) }
    }
    if (showClearConfirmation) {
        AlertDialog(
            onDismissRequest = { showClearConfirmation = false },
            title = { Text("Очистить журнал?") },
            text = { Text("Все сохранённые записи журнала будут удалены.") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirmation = false
                    onClear()
                }) { Text("Очистить журнал") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirmation = false }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun DesktopLogFilterRow(
    items: List<String>,
    selected: String,
    displayLevelLabels: Boolean = false,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                    if (displayLevelLabels) DesktopLogFilter.levelFilterLabel(item) else item,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (active) OzeroDesktopPalette.Ink else OzeroDesktopPalette.Text2,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}
