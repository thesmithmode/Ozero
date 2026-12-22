package ru.ozero.shared.routing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupSources

/** Local preview only. Rule-set matching, when available, uses already installed files. */
@Composable
fun RoutingRulePreviewCard(
    config: RoutingConfig,
    matchRuleSets: ((RoutingGroupSources, String) -> Boolean?)? = null,
) {
    var input by remember { mutableStateOf("") }
    var result by remember(config, input) { mutableStateOf<RoutingRulePreviewResult?>(null) }
    var busy by remember(config, input) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Card(Modifier.fillMaxWidth().testTag("routing_rule_preview")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Проверить правило", style = MaterialTheme.typography.titleMedium)
            Text(
                "Проверка условий и порядка групп для домена. Без DNS-запросов и подключения к сайту. " +
                    "Фактический маршрут зависит от движка и соединения.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text("Домен, например example.org") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("routing_rule_preview_domain"),
            )
            Button(
                enabled = input.isNotBlank() && !busy,
                onClick = {
                    val query = input
                    busy = true
                    scope.launch {
                        try {
                            result = withContext(Dispatchers.IO) {
                                RoutingRulePreview.check(config, query, matchRuleSets)
                            }
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text("Проверить") }
            result?.let { Text(routingRulePreviewMessage(it), Modifier.testTag("routing_rule_preview_result")) }
        }
    }
}

internal fun routingRulePreviewMessage(result: RoutingRulePreviewResult): String = when (result) {
    RoutingRulePreviewResult.InvalidDomain -> "Введите корректный домен без адреса страницы или IP."
    is RoutingRulePreviewResult.Match ->
        "Первое совпадение: " + result.priority + ". " + result.group.name + " → " +
            defaultRoutingActionLabel(result.group.action)
    is RoutingRulePreviewResult.Default ->
        "Группы не совпали → " + defaultRoutingActionLabel(result.action)
    is RoutingRulePreviewResult.Uncertain -> {
        val group = result.group?.let { "Группа " + result.priority + ": " + it.name + ". " }.orEmpty()
        val fallback = result.fallback?.let { " Маршрут по умолчанию: " + defaultRoutingActionLabel(it) + "." }
        group + "Результат не определён по одному домену. Нужны данные: " +
            result.reasons.joinToString(", ") + "." + fallback.orEmpty()
    }
}
