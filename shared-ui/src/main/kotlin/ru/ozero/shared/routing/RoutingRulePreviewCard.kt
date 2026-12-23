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
import androidx.compose.runtime.key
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
import kotlin.coroutines.cancellation.CancellationException

data class RoutingRulePreviewLabels(
    val title: String = "Проверить правило",
    val description: String = "Проверка условий и порядка групп для домена. Без DNS-запросов и подключения к сайту. " +
        "Фактический маршрут зависит от движка и соединения.",
    val input: String = "Домен, например example.org",
    val inputTag: String = "routing_rule_preview_domain",
    val resultTag: String = "routing_rule_preview_result",
)

/** Local preview only. Rule-set matching, when available, uses already installed files. */
@Composable
fun RoutingRulePreviewCard(
    config: RoutingConfig,
    matchRuleSets: ((RoutingGroupSources, String) -> Boolean?)? = null,
    preview: ((RoutingConfig, String) -> String)? = null,
    previewKey: Any? = null,
    labels: RoutingRulePreviewLabels = RoutingRulePreviewLabels(),
) {
    var input by remember { mutableStateOf("") }
    Card(Modifier.fillMaxWidth().testTag("routing_rule_preview")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(labels.title, style = MaterialTheme.typography.titleMedium)
            Text(labels.description, style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text(labels.input) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag(labels.inputTag),
            )
            key(config, input, previewKey) {
                val scope = rememberCoroutineScope()
                var result by remember { mutableStateOf<String?>(null) }
                var busy by remember { mutableStateOf(false) }
                Button(
                    enabled = input.isNotBlank() && !busy,
                    onClick = {
                        val query = input
                        busy = true
                        scope.launch {
                            try {
                                result = withContext(Dispatchers.IO) {
                                    preview?.invoke(config, query) ?: routingRulePreviewMessage(
                                        RoutingRulePreview.check(config, query, matchRuleSets),
                                    )
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                result = "Не удалось проверить правило. Повторите попытку."
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("Проверить") }
                result?.let { Text(it, Modifier.testTag(labels.resultTag)) }
            }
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
