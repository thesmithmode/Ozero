package ru.ozero.shared.routing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.shared.routingui.RuleSetKind

internal data class RemoteRuleSetForm(
    val previousId: String? = null,
    val id: String = "",
    val url: String = "",
    val kind: RuleSetKind = RuleSetKind.DOMAIN,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RemoteRuleSetsEditor(
    draft: RoutingGroupDraft,
    form: RemoteRuleSetForm?,
    onFormChange: (RemoteRuleSetForm?) -> Unit,
    onDraftChange: (RoutingGroupDraft) -> Unit,
) {
    var error by remember { mutableStateOf<String?>(null) }
    Text("Пользовательские списки правил")
    Text(
        "HTTPS URL бинарного списка sing-box (.srs). Снимите отметку, чтобы не использовать список в группе.",
        style = MaterialTheme.typography.bodySmall,
    )
    draft.remoteRuleSets.forEach { ruleSet ->
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = ruleSet.id in draft.remoteRuleSetIds,
                    onCheckedChange = { onDraftChange(draft.toggleRemoteRuleSet(ruleSet.id)) },
                    enabled = form == null,
                    modifier = Modifier.testTag("routing_remote_list_${ruleSet.id}"),
                )
                Text("${ruleSet.id} · ${ruleSet.kind.title()}")
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = {
                        error = null
                        onFormChange(RemoteRuleSetForm(ruleSet.id, ruleSet.id, ruleSet.url, ruleSet.kind))
                    },
                    enabled = form == null,
                ) { Text("Редактировать") }
                TextButton(
                    onClick = { onDraftChange(draft.removeRemoteRuleSet(ruleSet.id)) },
                    enabled = form == null,
                ) { Text("Удалить") }
            }
        }
    }
    if (form == null) {
        TextButton(onClick = {
            error = null
            onFormChange(RemoteRuleSetForm())
        }) { Text("Добавить HTTPS список") }
        return
    }
    RemoteRuleSetFields(form) {
        error = null
        onFormChange(it)
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = {
            try {
                val next = draft.saveRemoteRuleSet(form.previousId, form.id, form.url, form.kind)
                onDraftChange(next)
                onFormChange(null)
                error = null
            } catch (failure: RoutingDraftFailure) {
                error = failure.message
            }
        }) { Text("Применить список") }
        TextButton(onClick = {
            error = null
            onFormChange(null)
        }) { Text("Отмена списка") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteRuleSetFields(form: RemoteRuleSetForm, onChange: (RemoteRuleSetForm) -> Unit) {
    OutlinedTextField(
        value = form.id,
        onValueChange = { onChange(form.copy(id = it)) },
        label = { Text("ID списка") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = form.url,
        onValueChange = { onChange(form.copy(url = it)) },
        label = { Text("HTTPS URL") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RuleSetKind.values().forEach { kind ->
            FilterChip(
                selected = kind == form.kind,
                onClick = { onChange(form.copy(kind = kind)) },
                label = { Text(kind.title()) },
            )
        }
    }
}

private fun RuleSetKind.title(): String = when (this) {
    RuleSetKind.DOMAIN -> "Домены"
    RuleSetKind.IP -> "IP-подсети"
}
