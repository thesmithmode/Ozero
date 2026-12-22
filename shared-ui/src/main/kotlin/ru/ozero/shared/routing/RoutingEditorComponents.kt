package ru.ozero.shared.routing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RuleSetCatalog

/** Shared selectors for the ordered routing policy editor. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoutingActionSelector(
    selected: RoutingGroupAction,
    engines: List<String>,
    directAllowed: Boolean,
    label: (RoutingGroupAction) -> String,
    enabled: Boolean = true,
    modifierFor: (RoutingGroupAction) -> Modifier = { Modifier },
    onSelect: (RoutingGroupAction) -> Unit,
) {
    val choices = buildList {
        add(RoutingGroupAction.Auto)
        engines.distinct().forEach { add(RoutingGroupAction.engine(it)) }
        if (selected.kind == RoutingGroupActionKind.ENGINE && selected !in this) add(selected)
        if (directAllowed || selected.kind == RoutingGroupActionKind.DIRECT) add(RoutingGroupAction.Direct)
        add(RoutingGroupAction.Block)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.forEach { action ->
            FilterChip(
                selected = action == selected,
                onClick = { onSelect(action) },
                enabled = enabled &&
                    (action.kind != RoutingGroupActionKind.ENGINE || action.engineId in engines) &&
                    (action.kind != RoutingGroupActionKind.DIRECT || directAllowed),
                label = { Text(label(action)) },
                modifier = modifierFor(action),
            )
        }
    }
}

fun defaultRoutingActionLabel(action: RoutingGroupAction): String = when (action.kind) {
    RoutingGroupActionKind.AUTO -> "Текущий движок"
    RoutingGroupActionKind.ENGINE -> "Движок ${action.engineId}"
    RoutingGroupActionKind.DIRECT -> "Напрямую"
    RoutingGroupActionKind.BLOCK -> "Блокировать"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoutingDnsProviderSelector(provider: DnsProvider, onSelect: (DnsProvider) -> Unit, enabled: Boolean = true) {
    Text("Защищённый DNS для VPN")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DnsProvider.values().forEach { option ->
            FilterChip(
                selected = option == provider,
                onClick = { onSelect(option) },
                enabled = enabled,
                label = { Text(option.title) },
                modifier = Modifier.testTag("routing_dns_provider_${option.name.lowercase()}"),
            )
        }
    }
    Text(
        "Защищённые провайдеры используют DNS over HTTPS через VPN.",
        style = MaterialTheme.typography.bodySmall,
    )
}

data class RoutingGroupEditorTags(
    val editor: String = "routing_group_editor",
    val catalogSearch: String = "routing_catalog_search",
    val catalogEntry: String = "routing_catalog_",
)

/**
 * The same draft and validation are used on both platforms. Platform-specific application
 * selectors are supplied separately, because Android packages and desktop processes differ.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoutingGroupEditor(
    draft: RoutingGroupDraft,
    availableEngineIds: List<String>,
    directAllowed: Boolean,
    onDraftChange: (RoutingGroupDraft) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    error: String? = null,
    tags: RoutingGroupEditorTags = RoutingGroupEditorTags(),
    nameFieldModifier: Modifier = Modifier,
    title: String = "Группа правил",
    nameLabel: String = "Название группы",
    actionLabel: String = "Действие",
    actionText: (RoutingGroupAction) -> String = ::defaultRoutingActionLabel,
    platformFields: @Composable () -> Unit = {},
) {
    var catalogQuery by remember { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth().testTag(tags.editor)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (draft.original.matchAll) {
                Text(
                    "Для этой группы должны совпасть все виды условий.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            OutlinedTextField(
                value = draft.name,
                onValueChange = { onDraftChange(draft.copy(name = it)) },
                label = { Text(nameLabel) },
                singleLine = true,
                modifier = nameFieldModifier.fillMaxWidth(),
            )
            Text(actionLabel)
            RoutingActionSelector(
                RoutingGroupAction(draft.actionKind, draft.engineId),
                availableEngineIds,
                directAllowed,
                actionText,
            ) { onDraftChange(draft.copy(actionKind = it.kind, engineId = it.engineId)) }
            Text("DNS для доменов группы")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    RoutingDnsMode.AUTO to "Автоматически",
                    RoutingDnsMode.DIRECT to "Прямой DNS",
                    RoutingDnsMode.TUNNEL to "Через VPN",
                ).forEach { (mode, title) ->
                    FilterChip(
                        selected = draft.dnsMode == mode,
                        onClick = { onDraftChange(draft.copy(dnsMode = mode)) },
                        label = { Text(title) },
                    )
                }
            }
            Text("GeoIP / GeoSite и списки правил")
            OutlinedTextField(
                value = catalogQuery,
                onValueChange = { catalogQuery = it },
                label = { Text("Поиск по каталогу") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag(tags.catalogSearch),
            )
            val matches = RuleSetCatalog.search(catalogQuery)
            val shown = (
                matches.filter { it.id in draft.ruleSets } +
                    matches.filterNot { it.id in draft.ruleSets }
            ).take(12)
            shown.forEach { entry ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = entry.id in draft.ruleSets,
                        onCheckedChange = { onDraftChange(draft.toggleRuleSet(entry.id)) },
                        modifier = Modifier.testTag(tags.catalogEntry + entry.id),
                    )
                    Text("${entry.title} (${entry.id})", style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (matches.size > shown.size) {
                Text("Ещё ${matches.size - shown.size} — уточните поиск", style = MaterialTheme.typography.bodySmall)
            }
            ImportedRuleSets(draft, onDraftChange)
            RoutingListField("Домены (точное совпадение)", draft.domains) {
                onDraftChange(draft.copy(domains = it))
            }
            RoutingListField("Домены с поддоменами", draft.domainSuffixes) {
                onDraftChange(draft.copy(domainSuffixes = it))
            }
            RoutingListField("Ключевые слова в домене", draft.domainKeywords) {
                onDraftChange(draft.copy(domainKeywords = it))
            }
            RoutingListField("Регулярные выражения", draft.domainRegexes) { onDraftChange(draft.copy(domainRegexes = it)) }
            RoutingListField("IP-адреса и подсети", draft.ipCidrs) { onDraftChange(draft.copy(ipCidrs = it)) }
            RoutingListField("Порты (443 или 1000:2000)", draft.ports) { onDraftChange(draft.copy(ports = it)) }
            Text("Сеть")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RoutingNetwork.values().forEach { network ->
                    FilterChip(
                        selected = network in draft.networks,
                        onClick = {
                            val next = if (network in draft.networks) {
                                draft.networks - network
                            } else {
                                draft.networks + network
                            }
                            onDraftChange(draft.copy(networks = next))
                        },
                        label = { Text(network.singboxName.uppercase()) },
                    )
                }
            }
            Text("Протоколы")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RoutingModelRules.PROTOCOLS.forEach { protocol ->
                    FilterChip(
                        selected = protocol in draft.protocols,
                        onClick = {
                            val next = if (protocol in draft.protocols) {
                                draft.protocols - protocol
                            } else {
                                draft.protocols + protocol
                            }
                            onDraftChange(draft.copy(protocols = next))
                        },
                        label = { Text(protocol.uppercase()) },
                    )
                }
            }
            platformFields()
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onSave) { Text("Сохранить") }
                TextButton(onClick = onCancel) { Text("Отмена") }
            }
        }
    }
}

@Composable
private fun ImportedRuleSets(draft: RoutingGroupDraft, onDraftChange: (RoutingGroupDraft) -> Unit) {
    if (draft.original.sources.remoteRuleSets.isEmpty()) return
    Text("Импортированные внешние списки")
    draft.original.sources.remoteRuleSets.forEach { ruleSet ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = ruleSet.id in draft.remoteRuleSetIds,
                onCheckedChange = { checked ->
                    val ids = if (checked) {
                        draft.remoteRuleSetIds + ruleSet.id
                    } else {
                        draft.remoteRuleSetIds - ruleSet.id
                    }
                    onDraftChange(draft.copy(remoteRuleSetIds = ids))
                },
            )
            Text("${ruleSet.id} · ${ruleSet.kind.name}")
        }
    }
}

@Composable
fun RoutingListField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        minLines = 1,
        maxLines = 6,
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoutingGroupRow(
    name: String,
    priority: String,
    summary: String,
    enabled: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    editable: Boolean,
    canEnable: Boolean = true,
    onToggle: (Boolean) -> Unit,
    onMove: (Int) -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    switchModifier: Modifier = Modifier,
    editLabel: String = "Редактировать",
    removeLabel: String = "Удалить",
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(priority, style = MaterialTheme.typography.labelSmall)
                Text(name, style = MaterialTheme.typography.titleSmall)
                Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            androidx.compose.material3.Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                enabled = editable && (enabled || canEnable),
                modifier = switchModifier,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { onMove(-1) }, enabled = editable && canMoveUp) { Text("↑") }
            TextButton(onClick = { onMove(1) }, enabled = editable && canMoveDown) { Text("↓") }
            TextButton(onClick = onEdit, enabled = editable) { Text(editLabel) }
            TextButton(onClick = onRemove, enabled = editable) { Text(removeLabel) }
        }
    }
}
