package ru.ozero.desktop.settings

import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RuleSetStatus
import ru.ozero.shared.routing.routingEditorText
import ru.ozero.shared.routingui.RoutingConfig

private val ruleSetDateFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")

@Composable
internal fun RuleSetsCard(
    config: RoutingConfig,
    store: DesktopRuleSetStore,
    zone: ZoneId,
    onRefresh: () -> Unit,
) {
    val language = LocalDesktopLanguageTag.current
    fun text(key: String) = routingEditorText(key, language)
    val scope = rememberCoroutineScope()
    var statuses by remember(config, store) { mutableStateOf(emptyList<RuleSetStatus>()) }
    var lastUpdate by remember(store) { mutableStateOf<java.time.Instant?>(null) }
    var revision by remember { mutableStateOf(0) }
    LaunchedEffect(config, store) {
        val startedAt = revision
        val loaded = withContext(Dispatchers.IO) {
            runCatching { store.status(config) }.getOrDefault(emptyList()) to
                runCatching { store.lastUpdate() }.getOrNull()
        }
        if (revision == startedAt) {
            statuses = loaded.first
            lastUpdate = loaded.second
        }
    }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    SectionCard(text("sets")) {
        Text(
            lastUpdate?.let { text("updated").replace("{date}", ruleSetDateFormat.format(it.atZone(zone))) }
                ?: text("packaged"),
            modifier = Modifier.testTag(DesktopRoutingScreenTags.RULE_SETS),
        )
        Text(
            ruleSetSummary(statuses, language),
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
        RuleSetDetails(statuses, language)
        Button(
            enabled = !busy,
            onClick = {
                busy = true
                revision++
                scope.launch {
                    val (outcome, loadedStatuses, loadedLastUpdate) = withContext(Dispatchers.IO) {
                        Triple(
                            runCatching { store.update(config) },
                            runCatching { store.status(config) },
                            runCatching { store.lastUpdate() },
                        )
                    }
                    statuses = loadedStatuses.getOrDefault(statuses)
                    lastUpdate = loadedLastUpdate.getOrNull()
                    message = outcome.fold(
                        onSuccess = { report ->
                            if (report.failed.isEmpty()) {
                                text("updated_count").replace("{count}", report.updated.size.toString())
                            } else {
                                val cacheIsFull = DesktopRuleSetStore.REMOTE_CACHE_FULL_MESSAGE in report.failed.values
                                val fullCache = if (cacheIsFull) {
                                    " " + text("cache_full")
                                } else {
                                    ""
                                }
                                text("partial")
                                    .replace("{count}", report.updated.size.toString())
                                    .replace("{lists}", report.failed.keys.joinToString(", ")) + fullCache
                            }
                        },
                        onFailure = {
                            text("update_failed")
                        },
                    )
                    onRefresh()
                    busy = false
                }
            },
        ) { Text(text(if (busy) "updating" else "update")) }
        message?.let { Text(it) }
    }
}

@Composable
private fun RuleSetDetails(statuses: List<RuleSetStatus>, language: String) {
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(routingEditorText(if (expanded) "hide" else "show", language))
    }
    if (expanded) {
        statuses.forEach { status ->
            Text(ruleSetStatusLine(status, language), style = MaterialTheme.typography.bodySmall)
        }
    }
}

internal fun ruleSetSummary(statuses: List<RuleSetStatus>, language: String = "ru"): String {
    val counts = statuses.groupingBy { it.source }.eachCount()
    val cached = counts[RuleSetStatus.Source.CACHE] ?: 0
    val packaged = counts[RuleSetStatus.Source.PACKAGE] ?: 0
    val missing = counts[RuleSetStatus.Source.MISSING] ?: 0
    return routingEditorText("summary", language)
        .replace("{cached}", cached.toString())
        .replace("{packaged}", packaged.toString())
        .replace("{missing}", missing.toString())
}

internal fun ruleSetStatusLine(status: RuleSetStatus) = ruleSetStatusLine(status, "ru")

private fun ruleSetStatusLine(status: RuleSetStatus, language: String): String {
    val source = when (status.source) {
        RuleSetStatus.Source.CACHE -> "cached"
        RuleSetStatus.Source.PACKAGE -> "bundled"
        RuleSetStatus.Source.MISSING -> "missing"
    }
    val unit = routingEditorText("size_unit", language)
    val size = status.sizeBytes?.let { " · ${(it + 1023) / 1024} $unit" }.orEmpty()
    return "${status.title}: ${routingEditorText(source, language)}$size"
}
