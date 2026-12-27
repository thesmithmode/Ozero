package ru.ozero.app.ui.stats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroPalette

data class TrafficStatsLabels(
    val clearFilter: String,
    val allEngines: String,
    val sessions: String,
    val clearDescription: String,
    val clearTitle: String,
    val clearMessage: String,
    val clearConfirm: String,
    val clearCancel: String,
    val sortDescription: String,
    val deleteDescription: String,
)

data class TrafficStatsSessionItem(
    val id: String,
    val title: String,
    val traffic: String,
    val status: String? = null,
)

data class TrafficStatsEngineItem(val id: String, val received: String, val sent: String)

@Composable
fun <P : Enum<P>, S> SharedTrafficStatsScreen(
    periods: List<P>,
    period: P,
    periodLabel: @Composable (P) -> String,
    onPeriod: (P) -> Unit,
    engines: List<String>,
    selectedEngines: Set<String>,
    onEngine: (String) -> Unit,
    onClearEngines: () -> Unit,
    colorForEngine: (String) -> Color,
    received: String,
    sent: String,
    sessionCountText: String,
    chart: StatsChartData?,
    engineSummaries: List<TrafficStatsEngineItem>,
    sessions: List<TrafficStatsSessionItem>,
    sessionsExpanded: Boolean,
    onToggleSessions: () -> Unit,
    sorts: List<S>,
    sort: S,
    sortLabel: @Composable (S) -> String,
    onSort: (S) -> Unit,
    onClearSessions: () -> Unit,
    onDeleteSession: (String) -> Unit,
    labels: TrafficStatsLabels,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    hasNotices: Boolean = false,
    notices: @Composable () -> Unit = {},
    hasAfterSummary: Boolean = false,
    afterSummary: @Composable () -> Unit = {},
    hasEmptySessions: Boolean = false,
    emptySessions: @Composable () -> Unit = {},
    deleteTagPrefix: String = "delete_session_",
    chartTag: String = "traffic_chart",
) {
    val chartHeight = if (LocalDensity.current.fontScale > 1f) 216.dp else 180.dp
    TrafficStatsList(modifier = modifier.fillMaxSize().padding(horizontal = 16.dp), state = listState) {
        if (hasNotices) {
            item { notices() }
        }
        item { StatsPeriods(periods, period, onPeriod, periodLabel) }
        if (engines.size > 1 || selectedEngines.isNotEmpty()) {
            item {
                StatsEngineFilterRow(
                    (engines + selectedEngines).distinct().sorted(), selectedEngines, onEngine,
                    onClearEngines, labels.clearFilter, colorForEngine,
                )
            }
        }
        item { StatsSummary(received, sent, sessionCountText) }
        if (hasAfterSummary) {
            item { afterSummary() }
        }
        if (chart != null && chart.bucketCount >= 2) {
            item { StatsTrafficChart(chart, Modifier.fillMaxWidth().height(chartHeight).testTag(chartTag)) }
            item {
                StatsChartLegend(
                    chart.lines.keys.filter { it != "__all__" }.sorted(), chart.lines.size > 2,
                    labels.allEngines, OzeroPalette.Text, OzeroPalette.Text2, colorForEngine,
                )
            }
        }
        if (engineSummaries.size > 1) {
            item { TrafficEngineBreakdown(engineSummaries, colorForEngine) }
        }
        item {
            TrafficSessionsHeader(
                sessions.size, sessionsExpanded, onToggleSessions, sorts, sort, sortLabel,
                onSort, onClearSessions, labels,
            )
        }
        if (sessionsExpanded) {
            if (sessions.isEmpty() && hasEmptySessions) {
                item { emptySessions() }
            }
            items(sessions, key = { it.id }) { session ->
                TrafficSessionCard(session, labels.deleteDescription, deleteTagPrefix) { onDeleteSession(session.id) }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun TrafficEngineBreakdown(items: List<TrafficStatsEngineItem>, color: (String) -> Color) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            items.forEachIndexed { index, item ->
                if (index > 0) {
                    HorizontalDivider(Modifier.padding(vertical = 6.dp), color = OzeroPalette.Line)
                }
                val name: @Composable () -> Unit = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(Modifier.size(8.dp), CircleShape, color(item.id), content = {})
                        Text(item.id, style = MaterialTheme.typography.bodySmall)
                    }
                }
                val values: @Composable () -> Unit = {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "↓ ${item.received}", style = MaterialTheme.typography.bodySmall, color = OzeroPalette.Aqua,
                        )
                        Text("↑ ${item.sent}", style = MaterialTheme.typography.bodySmall, color = OzeroPalette.Amber)
                    }
                }
                if (LocalDensity.current.fontScale > 1f) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        name()
                        values()
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        name()
                        values()
                    }
                }
            }
        }
    }
}

@Composable
private fun <S> TrafficSessionsHeader(
    count: Int, expanded: Boolean, toggle: () -> Unit,
    sorts: List<S>, sort: S, sortLabel: @Composable (S) -> String, onSort: (S) -> Unit,
    onClear: () -> Unit, labels: TrafficStatsLabels,
) {
    var confirm by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val title: @Composable () -> Unit = {
        TextButton(onClick = toggle, modifier = Modifier.testTag("sessions_toggle")) {
            Icon(
                if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                null,
                Modifier.size(18.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(labels.sessions + if (count > 0) " ($count)" else "", style = MaterialTheme.typography.bodySmall)
        }
    }
    val actions: @Composable () -> Unit = {
        if (expanded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (count > 0) {
                    IconButton(onClick = { confirm = true }, modifier = Modifier.testTag("clear_sessions")) {
                        Icon(Icons.Filled.Delete, labels.clearDescription)
                    }
                }
                Box {
                    IconButton(
                        onClick = { menu = true },
                        modifier = Modifier.testTag("sort_menu")
                            .semantics { contentDescription = labels.sortDescription },
                    ) {
                        Text("↕", style = MaterialTheme.typography.bodySmall)
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        sorts.forEach { option ->
                            DropdownMenuItem(
                                text = { Text((if (option == sort) "✓ " else "    ") + sortLabel(option)) },
                                onClick = {
                                    onSort(option)
                                    menu = false
                                },
                            )
                        }
                    }
                }
            }
        }
    }
    if (LocalDensity.current.fontScale > 1f) {
        Column(Modifier.fillMaxWidth()) {
            title()
            actions()
        }
    } else {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            title()
            actions()
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false }, title = { Text(labels.clearTitle) },
            text = { Text(labels.clearMessage) }, confirmButton = {
                TextButton(
                    onClick = {
                        confirm = false
                        onClear()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = OzeroPalette.StateDanger),
                ) { Text(labels.clearConfirm) }
            }, dismissButton = { TextButton(onClick = { confirm = false }) { Text(labels.clearCancel) } },
        )
    }
}

@Composable
private fun TrafficSessionCard(
    session: TrafficStatsSessionItem, deleteDescription: String,
    deleteTagPrefix: String, onDelete: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth().testTag("session_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(
            Modifier.padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(session.title, style = MaterialTheme.typography.bodyMedium)
                Text(session.traffic, style = MaterialTheme.typography.bodySmall)
                session.status?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = OzeroPalette.Amber)
                }
            }
            IconButton(onClick = onDelete, modifier = Modifier.testTag(deleteTagPrefix + session.id)) {
                Icon(Icons.Filled.Delete, deleteDescription, tint = OzeroPalette.StateDanger)
            }
        }
    }
}
