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
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import kotlin.coroutines.cancellation.CancellationException

data class RoutingRulePreviewLabels(
    val title: String = routingEditorText("preview_title", "ru"),
    val input: String = routingEditorText("preview_input", "ru"),
    val inputTag: String = "routing_rule_preview_domain",
    val resultTag: String = "routing_rule_preview_result",
    val languageTag: String = "ru",
)

private sealed interface PreviewState {
    data object Idle : PreviewState
    data object Checking : PreviewState
    data class Complete(val message: String) : PreviewState
}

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
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text(labels.input) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag(labels.inputTag),
            )
            key(config, input, previewKey, labels.languageTag) {
                val scope = rememberCoroutineScope()
                var state by remember { mutableStateOf<PreviewState>(PreviewState.Idle) }
                val current = state
                Button(
                    enabled = input.isNotBlank() && current != PreviewState.Checking,
                    onClick = {
                        val query = input
                        state = PreviewState.Checking
                        scope.launch {
                            val message = try {
                                withContext(Dispatchers.IO) {
                                    preview?.invoke(config, query) ?: routingRulePreviewMessage(
                                        RoutingRulePreview.check(config, query, matchRuleSets),
                                        labels.languageTag,
                                    )
                                }
                            } catch (cancelled: CancellationException) {
                                state = PreviewState.Idle
                                throw cancelled
                            } catch (_: Exception) {
                                routingEditorText("preview_error", labels.languageTag)
                            }
                            state = PreviewState.Complete(message)
                        }
                    },
                ) { Text(routingEditorText("preview_check", labels.languageTag)) }
                if (current is PreviewState.Complete) Text(current.message, Modifier.testTag(labels.resultTag))
            }
        }
    }
}

internal fun routingRulePreviewMessage(
    result: RoutingRulePreviewResult,
    languageTag: String = "ru",
): String = when (result) {
    RoutingRulePreviewResult.InvalidDomain -> routingEditorText("preview_invalid", languageTag)
    is RoutingRulePreviewResult.Match -> routingEditorText("preview_match", languageTag)
        .replace("{priority}", result.priority.toString()).replace("{group}", result.group.name)
        .replace("{action}", previewActionLabel(result.group.action, languageTag))
    is RoutingRulePreviewResult.Default -> routingEditorText("preview_default", languageTag)
        .replace("{action}", previewActionLabel(result.action, languageTag))
    is RoutingRulePreviewResult.Uncertain -> {
        val group = result.group?.let {
            routingEditorText("preview_group", languageTag).replace("{priority}", result.priority.toString())
                .replace("{group}", it.name) + " "
        }.orEmpty()
        val fallback = result.fallback?.let {
            " " + routingEditorText("preview_fallback", languageTag)
                .replace("{action}", previewActionLabel(it, languageTag))
        }.orEmpty()
        group + routingEditorText("preview_uncertain", languageTag)
            .replace("{reasons}", result.reasons.joinToString(", ") { previewReason(it, languageTag) }) + fallback
    }
}

private fun previewActionLabel(action: RoutingGroupAction, languageTag: String): String = when (action.kind) {
    RoutingGroupActionKind.AUTO -> routingEditorText("policy_auto", languageTag)
    RoutingGroupActionKind.DIRECT -> routingEditorText("policy_direct", languageTag)
    RoutingGroupActionKind.BLOCK -> routingEditorText("policy_block", languageTag)
    RoutingGroupActionKind.ENGINE -> routingEditorText("preview_engine", languageTag)
        .replace("{engine}", action.engineId.toString())
}

private fun previewReason(reason: String, languageTag: String): String {
    val key = when (reason) {
        "адрес назначения и доступ к локальной сети" -> "preview_reason_destination"
        "списки GeoSite/GeoIP или SRS" -> "preview_reason_lists"
        "регулярное выражение" -> "preview_reason_regex"
        "IP-адрес" -> "preview_reason_ip"
        "порт" -> "preview_reason_port"
        "сеть TCP/UDP" -> "preview_reason_network"
        "протокол" -> "preview_reason_protocol"
        "приложение" -> "preview_reason_app"
        "пользователь" -> "preview_reason_user"
        else -> return reason
    }
    return routingEditorText(key, languageTag)
}
