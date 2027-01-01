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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RemoteRuleSetsEditor(
    draft: RoutingGroupDraft,
    form: RemoteRuleSetForm?,
    languageTag: String,
    onFormChange: (RemoteRuleSetForm?) -> Unit,
    onDraftChange: (RoutingGroupDraft) -> Unit,
) {
    var errorKey by remember { mutableStateOf<String?>(null) }
    Text(routingEditorText("remote_title", languageTag))
    Text(
        routingEditorText("remote_hint", languageTag),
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
                Text("${ruleSet.id} · ${ruleSet.kind.title(languageTag)}")
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = {
                        errorKey = null
                        onFormChange(RemoteRuleSetForm(ruleSet.id, ruleSet.id, ruleSet.url, ruleSet.kind))
                    },
                    enabled = form == null,
                ) { Text(routingEditorText("remote_edit", languageTag)) }
                TextButton(
                    onClick = { onDraftChange(draft.removeRemoteRuleSet(ruleSet.id)) },
                    enabled = form == null,
                ) { Text(routingEditorText("remote_remove", languageTag)) }
            }
        }
    }
    if (form == null) {
        TextButton(onClick = {
            errorKey = null
            onFormChange(RemoteRuleSetForm())
        }) { Text(routingEditorText("remote_add", languageTag)) }
        return
    }
    RemoteRuleSetFields(form, languageTag) {
        errorKey = null
        onFormChange(it)
    }
    errorKey?.let { Text(routingEditorText(it, languageTag), color = MaterialTheme.colorScheme.error) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = {
            try {
                val next = draft.saveRemoteRuleSet(form.previousId, form.id, form.url, form.kind, languageTag)
                onDraftChange(next)
                onFormChange(null)
                errorKey = null
            } catch (failure: RoutingDraftFailure) {
                errorKey = failure.key
            }
        }) { Text(routingEditorText("remote_apply", languageTag)) }
        TextButton(onClick = {
            errorKey = null
            onFormChange(null)
        }) { Text(routingEditorText("remote_cancel", languageTag)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteRuleSetFields(form: RemoteRuleSetForm, languageTag: String, onChange: (RemoteRuleSetForm) -> Unit) {
    OutlinedTextField(
        value = form.id,
        onValueChange = { onChange(form.copy(id = it)) },
        label = { Text(routingEditorText("remote_id", languageTag)) },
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
                label = { Text(kind.title(languageTag)) },
            )
        }
    }
}

private fun RuleSetKind.title(languageTag: String): String = routingEditorText(
    when (this) {
        RuleSetKind.DOMAIN -> "remote_domain"
        RuleSetKind.IP -> "remote_ip"
    },
    languageTag,
)
