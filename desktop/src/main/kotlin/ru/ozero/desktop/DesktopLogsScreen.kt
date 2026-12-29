package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import ru.ozero.app.ui.logs.LogFilterOption
import ru.ozero.app.ui.logs.SharedLogsActions
import ru.ozero.app.ui.logs.SharedLogsEntry
import ru.ozero.app.ui.logs.SharedLogsLabels
import ru.ozero.app.ui.logs.SharedLogsScreen
import ru.ozero.app.ui.logs.SharedLogsState
import ru.ozero.app.ui.logs.formatLogTime
import ru.ozero.desktop.settings.DesktopLogExport
import ru.ozero.desktop.settings.DesktopLogFilter
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.settings.desktopString
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteLogs
import ru.ozero.enginescore.formatRouteLogEvent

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
    routeEventFlow: StateFlow<List<RouteLogEvent>> = RouteLogs.buffer.events,
) {
    var selectedComponent by remember { mutableStateOf(DesktopLogFilter.ALL) }
    var selectedLevel by remember { mutableStateOf(DesktopLogFilter.ALL) }
    val routeEvents by routeEventFlow.collectAsState()
    val languageTag = LocalDesktopLanguageTag.current
    val displayEntries = remember(entries, routeEvents, languageTag) {
        (entries + routeLogLines(routeEvents)).map { DesktopUiText.render(it, languageTag) }
    }
    val components = remember(displayEntries) { DesktopLogFilter.components(displayEntries) }
    if (selectedComponent !in components) selectedComponent = DesktopLogFilter.ALL
    val filtered = remember(displayEntries, selectedComponent, selectedLevel) {
        DesktopLogFilter.filter(displayEntries, selectedComponent, selectedLevel)
    }
    val refresh by rememberUpdatedState(onRefresh)
    LaunchedEffect(logLocation) {
        while (true) {
            withContext(Dispatchers.IO) { delay(2_000) }
            refresh()
        }
    }
    SharedLogsScreen(
        labels = SharedLogsLabels(
            title = desktopString("logs_title"), back = desktopString("logs_back_cd"),
            copy = desktopString("logs_copy"), share = desktopString("logs_share_cd"),
            clear = desktopString("logs_clear_cd"), export = desktopString("logs_export"),
            count = desktopString("logs_footer_fmt", filtered.size, displayEntries.size),
        ),
        onBack = onBack,
        state = SharedLogsState(
            entries = filtered,
            components = components.map { LogFilterOption(it, it, "logs_filter_$it") },
            selectedComponent = selectedComponent,
            levels = listOf(DesktopLogFilter.ALL, "TRACE", "DEBUG", "INFO", "WARN", "ERROR")
                .map { LogFilterOption(it, it, "logs_filter_$it") },
            selectedLevel = selectedLevel,
            emptyLabel = desktopString("logs_empty"),
        ),
        actions = SharedLogsActions(
            onComponent = { selectedComponent = it },
            onLevel = { selectedLevel = it },
            onCopy = { level -> onCopy(exportLogs(displayEntries, level, false)) },
            onShare = { level -> onExport(exportLogs(displayEntries, level, true)) },
            onClear = {
                RouteLogs.buffer.clear()
                onClear()
            },
        ),
        key = { index, item -> "${item.timestamp}-$index-${item.component}" },
        present = { item ->
            val timestamp = runCatching { formatLogTime(Instant.parse(item.timestamp).toEpochMilli()) }
                .getOrDefault(item.timestamp)
            SharedLogsEntry(timestamp, item.component, item.level.name, item.message)
        },
        modifier = modifier,
        feedback = error ?: actionMessage,
    )
}

private fun exportLogs(entries: List<String>, level: String, trailingNewline: Boolean): String {
    val lines = if (level == "TRACE") {
        entries
    } else {
        DesktopLogFilter.filter(entries, DesktopLogFilter.ALL, level).map { it.source }
    }
    val result = lines.joinToString("\n")
    return DesktopLogExport.sanitize(if (trailingNewline && result.isNotEmpty()) "$result\n" else result)
}

internal fun routeLogLines(events: List<RouteLogEvent>): List<String> = events.map {
    "${Instant.ofEpochMilli(it.timestampMs)} INFO [route] ${formatRouteLogEvent(it)}"
}
