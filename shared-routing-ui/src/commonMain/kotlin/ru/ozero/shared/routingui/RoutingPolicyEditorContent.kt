package ru.ozero.shared.routingui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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

data class RoutingPolicyEditorLabels(
    val title: String = "Routing rules",
    val defaultAction: String = "Default action",
    val priority: String = "Priority",
    val enabled: String = "Enabled",
    val processNames: String = "Process names, one per line",
    val processPaths: String = "Process paths, one per line",
    val domains: String = "Exact domains, one per line",
    val domainSuffixes: String = "Domain suffixes, one per line",
    val ipCidrs: String = "IP addresses or CIDRs, one per line",
    val engine: String = "Engine",
    val direct: String = "Direct",
    val block: String = "Block",
    val activeEngine: String = "Active engine",
    val addRule: String = "Add rule",
    val removeRule: String = "Remove",
    val noRules: String = "No routing rules yet",
    val import: String = "Import",
    val export: String = "Export",
    val importJsonHint: String = "Paste a routing policy JSON document",
    val applyImport: String = "Apply import",
)

object RoutingPolicyEditorTags {
    const val SCREEN = "routing_policy_editor"
    const val DEFAULT_ACTION = "routing_policy_default_action"
    const val RULES = "routing_policy_rules"
    const val ADD_RULE = "routing_policy_add_rule"
    const val IMPORT = "routing_policy_import"
    const val EXPORT = "routing_policy_export"
    const val IMPORT_JSON = "routing_policy_import_json"
    const val APPLY_IMPORT = "routing_policy_apply_import"
    const val RULE_PREFIX = "routing_policy_rule_"
}

@Composable
fun RoutingPolicyEditorContent(
    policy: RoutingPolicyModel,
    engineOptions: List<RoutingEngineOption>,
    labels: RoutingPolicyEditorLabels = RoutingPolicyEditorLabels(),
    editable: Boolean = true,
    onPolicyChange: (RoutingPolicyModel) -> Unit,
    onImportJson: (String) -> Unit,
    onExport: (RoutingPolicyModel) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize().testTag(RoutingPolicyEditorTags.SCREEN)) {
        Text(
            text = labels.title,
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
        )
        RoutingPolicyDefaultAction(policy, engineOptions, labels, editable, onPolicyChange)
        RoutingPolicyImportExport(policy, labels, editable, onImportJson, onExport)
        if (policy.rules.isEmpty()) {
            Text(
                text = labels.noRules,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f).testTag(RoutingPolicyEditorTags.RULES),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(RoutingPolicyEditorEvents.rulesForDisplay(policy), key = { it.id }) { rule ->
                    RoutingRuleCard(
                        rule = rule,
                        engineOptions = engineOptions,
                        labels = labels,
                        editable = editable,
                        onChange = { updated ->
                            onPolicyChange(RoutingPolicyEditorEvents.updateRule(policy, updated))
                        },
                        onRemove = {
                            onPolicyChange(RoutingPolicyEditorEvents.removeRule(policy, rule.id))
                        },
                    )
                }
            }
        }
        Button(
            onClick = {
                onPolicyChange(RoutingPolicyEditorEvents.addRule(policy, "rule-${kotlin.random.Random.nextLong()}"))
            },
            enabled = editable && policy.rules.size < RoutingPolicyModelLimits.MAX_RULES,
            modifier = Modifier.align(Alignment.End).padding(horizontal = 16.dp, vertical = 10.dp)
                .testTag(RoutingPolicyEditorTags.ADD_RULE),
        ) {
            Text(labels.addRule)
        }
    }
}

@Composable
private fun RoutingPolicyImportExport(
    policy: RoutingPolicyModel,
    labels: RoutingPolicyEditorLabels,
    editable: Boolean,
    onImportJson: (String) -> Unit,
    onExport: (RoutingPolicyModel) -> Unit,
) {
    var importExpanded by remember { mutableStateOf(false) }
    var importJson by remember { mutableStateOf("") }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        TextButton(
            onClick = { importExpanded = !importExpanded },
            enabled = editable,
            modifier = Modifier.testTag(RoutingPolicyEditorTags.IMPORT),
        ) {
            Text(labels.import)
        }
        TextButton(
            onClick = { onExport(policy) },
            modifier = Modifier.testTag(RoutingPolicyEditorTags.EXPORT),
        ) {
            Text(labels.export)
        }
    }
    if (importExpanded) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = importJson,
                onValueChange = { importJson = it },
                label = { Text(labels.importJsonHint) },
                minLines = 4,
                enabled = editable,
                modifier = Modifier.fillMaxWidth().testTag(RoutingPolicyEditorTags.IMPORT_JSON),
            )
            TextButton(
                onClick = { onImportJson(importJson) },
                enabled = editable && importJson.isNotBlank(),
                modifier = Modifier.align(Alignment.End).testTag(RoutingPolicyEditorTags.APPLY_IMPORT),
            ) {
                Text(labels.applyImport)
            }
        }
    }
}

@Composable
private fun RoutingPolicyDefaultAction(
    policy: RoutingPolicyModel,
    engineOptions: List<RoutingEngineOption>,
    labels: RoutingPolicyEditorLabels,
    editable: Boolean,
    onPolicyChange: (RoutingPolicyModel) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
            .testTag(RoutingPolicyEditorTags.DEFAULT_ACTION),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(labels.defaultAction, style = MaterialTheme.typography.titleMedium)
            RoutingPolicyActionEditor(
                target = policy.defaultAction,
                engineOptions = engineOptions,
                labels = labels,
                editable = editable,
                onTargetChange = { onPolicyChange(policy.copy(defaultAction = it)) },
            )
        }
    }
}

@Composable
private fun RoutingRuleCard(
    rule: RoutingPolicyRuleModel,
    engineOptions: List<RoutingEngineOption>,
    labels: RoutingPolicyEditorLabels,
    editable: Boolean,
    onChange: (RoutingPolicyRuleModel) -> Unit,
    onRemove: () -> Unit,
) {
    var priorityText by remember(rule.id, rule.priority) { mutableStateOf(rule.priority.toString()) }
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            .testTag(RoutingPolicyEditorTags.RULE_PREFIX + rule.id),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = rule.enabled,
                    onCheckedChange = { onChange(rule.copy(enabled = it)) },
                    enabled = editable,
                )
                Text(labels.enabled, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.weight(1f))
                OutlinedTextField(
                    value = priorityText,
                    onValueChange = { value ->
                        priorityText = value
                        RoutingPolicyEditorEvents.parsePriority(value)?.let { onChange(rule.copy(priority = it)) }
                    },
                    label = { Text(labels.priority) },
                    enabled = editable,
                    singleLine = true,
                    modifier = Modifier.width(132.dp),
                )
                TextButton(onClick = onRemove, enabled = editable) { Text(labels.removeRule) }
            }
            SelectorField(labels.processNames, rule.processNames, editable) {
                rule.copy(processNames = it).takeIf(RoutingPolicyRuleModel::hasSelectors)?.let(onChange)
            }
            SelectorField(labels.processPaths, rule.processPaths, editable) {
                rule.copy(processPaths = it).takeIf(RoutingPolicyRuleModel::hasSelectors)?.let(onChange)
            }
            SelectorField(
                labels.domains,
                rule.domains,
                editable,
                normalizeValue = { RoutingPolicyEditorEvents.normalizeDomainSelector(it) },
            ) {
                rule.copy(domains = it).takeIf(RoutingPolicyRuleModel::hasSelectors)?.let(onChange)
            }
            SelectorField(
                labels.domainSuffixes,
                rule.domainSuffixes,
                editable,
                normalizeValue = { RoutingPolicyEditorEvents.normalizeDomainSelector(it, suffix = true) },
            ) {
                rule.copy(domainSuffixes = it).takeIf(RoutingPolicyRuleModel::hasSelectors)?.let(onChange)
            }
            SelectorField(labels.ipCidrs, rule.ipCidrs, editable) {
                rule.copy(ipCidrs = it).takeIf(RoutingPolicyRuleModel::hasSelectors)?.let(onChange)
            }
            RoutingPolicyActionEditor(
                target = rule.action,
                engineOptions = engineOptions,
                labels = labels,
                editable = editable,
                onTargetChange = { onChange(rule.copy(action = it)) },
            )
        }
    }
}

@Composable
private fun SelectorField(
    label: String,
    values: List<String>,
    editable: Boolean,
    normalizeValue: (String) -> String = { it },
    onValuesChange: (List<String>) -> Unit,
) {
    var draft by remember(values) { mutableStateOf(values.joinToString("\n")) }
    OutlinedTextField(
        value = draft,
        onValueChange = { text ->
            draft = text
            val cleaned = RoutingPolicyEditorEvents.normalizeSelectorLines(text, normalizeValue)
            if (RoutingPolicyEditorEvents.isValidSelectorValues(cleaned)) onValuesChange(cleaned)
        },
        label = { Text(label) },
        minLines = 2,
        enabled = editable,
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RoutingPolicyActionEditor(
    target: RoutingPolicyTarget,
    engineOptions: List<RoutingEngineOption>,
    labels: RoutingPolicyEditorLabels,
    editable: Boolean,
    onTargetChange: (RoutingPolicyTarget) -> Unit,
) {
    val actions = listOf(
        RoutingPolicyActionKind.ENGINE to labels.engine,
        RoutingPolicyActionKind.DIRECT to labels.direct,
        RoutingPolicyActionKind.BLOCK to labels.block,
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            actions.forEachIndexed { index, (kind, label) ->
                SegmentedButton(
                    selected = target.kind == kind,
                    onClick = {
                        onTargetChange(
                            if (kind == RoutingPolicyActionKind.ENGINE) {
                                target.copy(kind = kind, engineId = null)
                            } else {
                                RoutingPolicyTarget(kind = kind)
                            },
                        )
                    },
                    enabled = editable,
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = actions.size),
                ) {
                    Text(label)
                }
            }
        }
        if (target.kind == RoutingPolicyActionKind.ENGINE) {
            val choices = listOf(RoutingEngineOption(null, labels.activeEngine))
                .plus(engineOptions.filter { it.id != null })
                .distinctBy { it.id }
            var expanded by remember { mutableStateOf(false) }
            val selectedLabel = choices.firstOrNull { it.id == target.engineId }?.label ?: labels.activeEngine
            Box {
                TextButton(onClick = { expanded = true }, enabled = editable) {
                    Text("${labels.engine}: $selectedLabel")
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    choices.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(option.label) },
                            onClick = {
                                expanded = false
                                onTargetChange(target.copy(engineId = option.id))
                            },
                            enabled = editable,
                        )
                    }
                }
            }
        }
    }
}
