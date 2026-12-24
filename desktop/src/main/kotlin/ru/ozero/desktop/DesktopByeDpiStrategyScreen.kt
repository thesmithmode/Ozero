package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCatalog
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult
import ru.ozero.desktop.engines.byedpi.desktopByeDpiStrategyRank
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.settings.desktopString
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

@Composable
internal fun DesktopByeDpiStrategyScreen(
    modifier: Modifier,
    state: DesktopByeDpiStrategyState,
    canStart: Boolean,
    canApply: Boolean,
    onBack: () -> Unit,
    onStart: (String) -> Unit,
    onStop: () -> Unit,
    onApply: (DesktopByeDpiStrategyResult) -> Unit,
    onShowPrevious: () -> Unit = {},
) {
    var group by remember { mutableStateOf(DesktopByeDpiStrategyCatalog.choices.first()) }
    var groupPicked by remember { mutableStateOf(false) }
    LaunchedEffect(state.groupId, groupPicked) {
        if (!groupPicked) {
            DesktopByeDpiStrategyCatalog.choices.firstOrNull { it.first == state.groupId }?.let {
                group = it
            }
        }
    }
    var chooseGroup by remember { mutableStateOf(false) }
    val busy = state.running || state.cleanupPending
    val ranked = remember(state.results) { state.results.sortedWith(desktopByeDpiStrategyRank) }
    LazyColumn(
        modifier = modifier.fillMaxWidth().testTag("desktop-byedpi-strategy-screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("heading") {
            TextButton(onClick = onBack) { Text(desktopString("settings_back")) }
            Text(desktopString("strategy_test_title"), style = MaterialTheme.typography.titleLarge)
            Text(
                desktopString("desktop_bye_strategy_note"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item("controls") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { chooseGroup = true },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("desktop-byedpi-strategy-group"),
                ) { Text(group.second) }
                DropdownMenu(expanded = chooseGroup, onDismissRequest = { chooseGroup = false }) {
                    DesktopByeDpiStrategyCatalog.choices.forEach {
                        DropdownMenuItem(text = { Text(it.second) }, onClick = {
                            group = it
                            groupPicked = true
                            chooseGroup = false
                        })
                    }
                }
                if (busy) {
                    OutlinedButton(
                        onClick = onStop, modifier = Modifier.fillMaxWidth().testTag("desktop-byedpi-strategy-stop"),
                    ) {
                        Text(desktopString("strategy_test_stop"))
                    }
                } else {
                    Button(
                        onClick = { onStart(group.first) }, enabled = canStart,
                        modifier = Modifier.fillMaxWidth().testTag("desktop-byedpi-strategy-start"),
                    ) { Text(desktopString("strategy_test_start")) }
                }
                if (!busy && !canStart) InfoCard(desktopString("strategy_test_vpn_running_error"))
                if (state.total > 0) {
                    Text("${state.groupName.orEmpty()} · ${state.results.size} / ${state.total}")
                }
                StrategyHistoryNote(state)
                val currentIncomplete = state.groupId != null && state.completedAtMillis == null
                val saveFailed = state.historyWarning == DesktopByeDpiStrategyState.HistoryWarning.SAVE_FAILED
                if (!busy && (currentIncomplete || saveFailed)) {
                    TextButton(
                        onClick = {
                            groupPicked = false
                            onShowPrevious()
                        },
                        modifier = Modifier.fillMaxWidth().testTag("desktop-byedpi-strategy-previous"),
                    ) {
                        Text(desktopString("desktop_bye_strategy_previous"))
                    }
                }
                if (state.cleanupPending) {
                    Text(
                        desktopString("desktop_bye_strategy_cleanup"),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                state.error?.let { InfoCard(it) }
            }
        }
        items(ranked, key = { it.candidate.original }) { result ->
            StrategyResultCard(result, canApply && !busy, onApply)
        }
    }
}

@Composable
private fun StrategyHistoryNote(state: DesktopByeDpiStrategyState) {
    state.completedAtMillis?.let {
        val date = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
            .withLocale(Locale.forLanguageTag(LocalDesktopLanguageTag.current))
            .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(it))
        Text(
            desktopString("desktop_bye_strategy_history", date),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    state.historyWarning?.let { warning ->
        val key = when (warning) {
            DesktopByeDpiStrategyState.HistoryWarning.READ_FAILED -> "desktop_bye_strategy_history_read_failed"
            DesktopByeDpiStrategyState.HistoryWarning.SAVE_FAILED -> "desktop_bye_strategy_history_save_failed"
            DesktopByeDpiStrategyState.HistoryWarning.NO_SAVED_SCAN -> "desktop_bye_strategy_history_empty"
        }
        InfoCard(desktopString(key))
    }
}

@Composable
private fun StrategyResultCard(
    result: DesktopByeDpiStrategyResult,
    canApply: Boolean,
    onApply: (DesktopByeDpiStrategyResult) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(result.candidate.arguments ?: result.candidate.original, style = MaterialTheme.typography.bodySmall)
        val summary = when {
            result.candidate.arguments == null -> desktopString("desktop_bye_strategy_unsupported")
            result.startFailed -> desktopString("desktop_bye_strategy_start_failed")
            else -> desktopString("desktop_bye_strategy_score", result.successfulSites, result.sites.size)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(summary, modifier = Modifier.weight(1f))
            result.meanLatencyMillis?.let { Text("$it ms") }
        }
        if (result.sites.isNotEmpty()) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(desktopString(if (expanded) "desktop_bye_strategy_hide" else "desktop_bye_strategy_details"))
            }
            if (expanded) {
                result.sites.forEach { site ->
                    Text(
                        "${site.host}: ${site.status?.let { "HTTP $it" } ?: site.failure?.name ?: "—"}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
        if (result.successfulSites > 0) {
            OutlinedButton(onClick = { onApply(result) }, enabled = canApply, modifier = Modifier.fillMaxWidth()) {
                Text(desktopString("strategy_test_apply"))
            }
        }
    }
}
