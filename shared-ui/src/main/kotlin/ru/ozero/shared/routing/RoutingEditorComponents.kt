package ru.ozero.shared.routing

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Locale
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RoutingRegionSelection
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetEntry

/** Shared country picker; selected rules remain ordinary editable routing groups. */
@Composable
fun RoutingRegionSelector(
    config: RoutingConfig,
    directAllowed: Boolean,
    onChange: (RoutingConfig) -> Boolean,
    localizedText: (String) -> String,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    tag: String = "routing_region_selector",
    languageTag: String = "",
) {
    val displayLocale = remember(languageTag) {
        Locale.forLanguageTag(languageTag.ifBlank { Locale.getDefault().toLanguageTag() })
    }
    val countries = remember(languageTag) {
        (Locale.getISOCountries().toSet() + "XK").map { code ->
            val name = Locale("", code).getDisplayCountry(displayLocale).ifBlank { code }
            code to name
        }.sortedBy { it.second.lowercase(Locale.ROOT) }
    }
    val selectedCode = RoutingRegionSelection.selectedCountry(config)
    val selectedName = countries.firstOrNull { it.first.equals(selectedCode, ignoreCase = true) }?.second
    val selectedGroup = selectedCode?.let { code ->
        config.groups.lastOrNull { it.id == RoutingRegionSelection.GROUP_ID_PREFIX + code }
    }
    var dialogOpen by remember { mutableStateOf(false) }
    val pickerFocus = remember { FocusRequester() }
    var query by remember { mutableStateOf("") }
    var selectionError by remember { mutableStateOf<String?>(null) }
    val regionAction = if (directAllowed) RoutingGroupAction.Direct else RoutingGroupAction.Auto
    val regionNotice = when {
        directAllowed && config == RoutingPresets.russia() -> "routing_region_default_effect"
        !directAllowed -> "routing_region_windows_effect"
        config.finalAction == regionAction -> "routing_region_same_fallback"
        else -> null
    }
    RoutingRegionBackHandler(dialogOpen) { dialogOpen = false }
    LaunchedEffect(dialogOpen) {
        if (dialogOpen) pickerFocus.requestFocus()
    }
    Column(modifier.fillMaxWidth().testTag(tag)) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(localizedText("routing_region_title"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        selectedName?.let { "$it (${selectedCode?.uppercase()})" }
                            ?: localizedText("routing_region_none"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (selectedCode != null) {
                        Text(
                            localizedText(
                                if (selectedGroup?.action?.kind == RoutingGroupActionKind.DIRECT) {
                                    "routing_region_direct"
                                } else {
                                    "routing_region_vpn"
                                },
                            ),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                TextButton(
                    enabled = enabled,
                    onClick = {
                        query = ""
                        selectionError = null
                        dialogOpen = true
                    },
                    modifier = Modifier.testTag("$tag.open"),
                ) { Text(localizedText("routing_region_choose")) }
            }
        }
        if (dialogOpen) {
            val normalizedQuery = query.trim()
            val matches = countries.filter { (code, name) ->
                normalizedQuery.isBlank() ||
                    code.contains(normalizedQuery, ignoreCase = true) ||
                    name.contains(normalizedQuery, ignoreCase = true)
            }.sortedWith(
                compareByDescending<Pair<String, String>> { it.first.equals(normalizedQuery, ignoreCase = true) }
                    .thenBy { it.second.lowercase(Locale.ROOT) },
            )
            Card(
                Modifier.fillMaxWidth().testTag("$tag.dialog")
                    .onPreviewKeyEvent { event ->
                        if (event.key == Key.Escape && event.type == KeyEventType.KeyUp) {
                            dialogOpen = false
                            true
                        } else {
                            false
                        }
                    }
                    .focusRequester(pickerFocus).focusable(),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(localizedText("routing_region_dialog_title"), style = MaterialTheme.typography.titleMedium)
                    regionNotice?.let {
                        Text(localizedText(it), style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(
                        value = query,
                        onValueChange = {
                            query = it
                            selectionError = null
                        },
                        label = { Text(localizedText("routing_region_search_hint")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("$tag.search"),
                    )
                    LazyColumn(
                        Modifier.fillMaxWidth().height(240.dp),
                    ) {
                        items(matches, key = { it.first }) { (code, name) ->
                            TextButton(
                                enabled = enabled,
                                onClick = {
                                    val result = RoutingRegionSelection.prepare(config, code, directAllowed)
                                    selectionError = result.error?.let(::localizedRegionError)
                                    if (result.error == null) {
                                        if (onChange(result.config)) {
                                            dialogOpen = false
                                        } else {
                                            selectionError = "routing_region_save_failed"
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().testTag("$tag.country.$code"),
                            ) { Text("$name ($code)") }
                        }
                    }
                    if (matches.isEmpty()) {
                        Text(localizedText("routing_region_no_results"), style = MaterialTheme.typography.bodySmall)
                    }
                    selectionError?.let { Text(localizedText(it), color = MaterialTheme.colorScheme.error) }
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        TextButton(
                            enabled = enabled,
                            onClick = {
                                val result = RoutingRegionSelection.prepare(config, null, directAllowed)
                                selectionError = result.error?.let(::localizedRegionError)
                                if (result.error == null) {
                                    if (onChange(result.config)) {
                                        dialogOpen = false
                                    } else {
                                        selectionError = "routing_region_save_failed"
                                    }
                                }
                            },
                            modifier = Modifier.testTag("$tag.clear"),
                        ) { Text(localizedText("routing_region_none")) }
                        TextButton(
                            onClick = { dialogOpen = false },
                            modifier = Modifier.testTag("$tag.cancel"),
                        ) { Text(localizedText("routing_region_cancel")) }
                    }
                }
            }
        }
    }
}

private fun localizedRegionError(message: String): String = when {
    message.startsWith("A user group") -> "routing_region_error_group_id"
    message.startsWith("A different rule-set") -> "routing_region_error_rule_set_id"
    else -> "routing_region_error_limit"
}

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
    transports: Map<String, String> = emptyMap(),
    onSelect: (RoutingGroupAction) -> Unit,
) {
    val variants = transports.filterKeys { it in engines }
    val visibleTransport = selected.engineId?.takeIf { it in variants } ?: variants.keys.firstOrNull()
    val visibleEngines = engines.filter { it !in variants || it == visibleTransport }
    val choices = buildList {
        add(RoutingGroupAction.Auto)
        visibleEngines.distinct().forEach { add(RoutingGroupAction.engine(it)) }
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
    if (variants.size > 1 && selected.engineId in variants) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            variants.forEach { (id, name) ->
                FilterChip(
                    selected = selected.engineId == id,
                    onClick = { onSelect(RoutingGroupAction.engine(id)) },
                    enabled = enabled,
                    label = { Text(name) },
                )
            }
        }
    }
    if (selected.kind == RoutingGroupActionKind.ENGINE && selected.engineId !in engines) {
        Text("Выбранный движок недоступен. Выберите доступное действие.", color = MaterialTheme.colorScheme.error)
    }
    if (selected.kind == RoutingGroupActionKind.DIRECT && !directAllowed) {
        Text("Прямой маршрут недоступен в текущем режиме.", color = MaterialTheme.colorScheme.error)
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
    Text("DNS-провайдер")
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
        "Именованные провайдеры используют DNS over HTTPS. При прямом DNS запросы идут вне VPN.",
        style = MaterialTheme.typography.bodySmall,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoutingGroupDnsSelector(
    draft: RoutingGroupDraft,
    directAllowed: Boolean,
    onSelect: (RoutingDnsMode) -> Unit,
) {
    Text("DNS для доменов группы")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            RoutingDnsMode.AUTO to "Автоматически",
            RoutingDnsMode.DIRECT to "Прямой DNS",
            RoutingDnsMode.TUNNEL to "Через VPN",
        ).forEach { (mode, title) ->
            FilterChip(
                selected = draft.dnsMode == mode,
                onClick = { onSelect(mode) },
                enabled = mode != RoutingDnsMode.DIRECT || directAllowed,
                label = { Text(title) },
                modifier = Modifier.testTag("routing_dns_mode_${mode.name.lowercase()}"),
            )
        }
    }
    Text(
        routingDnsPreferenceLabel(draft.dnsMode, draft.actionKind, directAllowed),
        style = MaterialTheme.typography.bodySmall,
    )
    Text(
        "Прямой DNS применяется, когда приоритет можно определить по имени. Иначе используется DNS через VPN.",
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
    transports: Map<String, String> = emptyMap(),
    languageTag: String = "ru",
    platformFields: @Composable () -> Unit = {},
) {
    var catalogQuery by remember(draft.original.id) { mutableStateOf("") }
    var ruleSetForm by remember(draft.original.id) { mutableStateOf<RemoteRuleSetForm?>(null) }
    Card(modifier = Modifier.fillMaxWidth().testTag(tags.editor)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(routingEditorText("match", languageTag))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    false to routingEditorText("any", languageTag),
                    true to routingEditorText("all", languageTag),
                ).forEach { (all, label) ->
                    FilterChip(
                        selected = draft.matchAll == all,
                        onClick = { onDraftChange(draft.copy(matchAll = all)) },
                        label = { Text(label) },
                    )
                }
            }
            Text(
                "Значения одного типа объединяются по ИЛИ. Порты и диапазоны составляют один тип, " +
                    "как и списки правил. В режиме «Все типы» должны совпасть все заполненные типы.",
                style = MaterialTheme.typography.bodySmall,
            )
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
                transports = transports,
            ) { onDraftChange(draft.copy(actionKind = it.kind, engineId = it.engineId)) }
            RoutingGroupDnsSelector(draft, directAllowed) { onDraftChange(draft.copy(dnsMode = it)) }
            Text(routingEditorText("catalog_heading", languageTag))
            OutlinedTextField(
                value = catalogQuery,
                onValueChange = { catalogQuery = it },
                label = { Text(routingEditorText("search", languageTag)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag(tags.catalogSearch),
            )
            RoutingCatalogPicker(draft, catalogQuery, tags.catalogEntry, languageTag) { id ->
                onDraftChange(draft.toggleRuleSet(id))
            }
            RemoteRuleSetsEditor(draft, ruleSetForm, { ruleSetForm = it }, onDraftChange)
            RoutingListField(routingEditorText("domains", languageTag), draft.domains) {
                onDraftChange(draft.copy(domains = it))
            }
            RoutingListField(routingEditorText("suffixes", languageTag), draft.domainSuffixes) {
                onDraftChange(draft.copy(domainSuffixes = it))
            }
            RoutingListField(routingEditorText("keywords", languageTag), draft.domainKeywords) {
                onDraftChange(draft.copy(domainKeywords = it))
            }
            RoutingListField(routingEditorText("regex", languageTag), draft.domainRegexes) {
                onDraftChange(draft.copy(domainRegexes = it))
            }
            RoutingListField(routingEditorText("ip", languageTag), draft.ipCidrs) {
                onDraftChange(draft.copy(ipCidrs = it))
            }
            RoutingListField(routingEditorText("ports", languageTag), draft.ports) {
                onDraftChange(draft.copy(ports = it))
            }
            Text(routingEditorText("network", languageTag))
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
            Text(routingEditorText("protocols", languageTag))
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
                Button(onClick = onSave, enabled = ruleSetForm == null) { Text(routingEditorText("save", languageTag)) }
                TextButton(onClick = onCancel) { Text(routingEditorText("cancel", languageTag)) }
            }
        }
    }
}

/** Selected entries remain available for removal independently of the search and result limit. */
@Composable
private fun RoutingCatalogPicker(
    draft: RoutingGroupDraft,
    query: String,
    tagPrefix: String,
    languageTag: String,
    onToggle: (String) -> Unit,
) {
    val selected = draft.ruleSets.sorted()
    if (selected.isNotEmpty()) {
        Text(routingEditorText("catalog_selected", languageTag), style = MaterialTheme.typography.titleSmall)
        selected.forEach { id ->
            CatalogRuleSetRow(id, RuleSetCatalog.find(id), true, tagPrefix, onToggle)
        }
    }
    val matches = RuleSetCatalog.search(query).filterNot { it.id in draft.ruleSets }
    Text(routingEditorText("catalog", languageTag), style = MaterialTheme.typography.titleSmall)
    matches.take(12).forEach { entry ->
        CatalogRuleSetRow(entry.id, entry, false, tagPrefix, onToggle)
    }
    if (matches.size > 12) {
        Text(
            routingEditorText("catalog_more", languageTag).replace("{count}", (matches.size - 12).toString()),
            style = MaterialTheme.typography.bodySmall,
        )
    } else if (matches.isEmpty() && query.isNotBlank()) {
        Text(routingEditorText("catalog_none", languageTag), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun CatalogRuleSetRow(
    id: String,
    entry: RuleSetEntry?,
    selected: Boolean,
    tagPrefix: String,
    onToggle: (String) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(
            checked = selected,
            onCheckedChange = { onToggle(id) },
            modifier = Modifier.testTag(tagPrefix + id),
        )
        Text(entry?.let { "${it.title} ($id)" } ?: id, style = MaterialTheme.typography.bodyMedium)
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
                if (summary.isNotEmpty()) {
                    Text(
                        summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            androidx.compose.material3.Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                enabled = editable && (enabled || canEnable),
                modifier = switchModifier,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                onClick = { onMove(-1) },
                enabled = editable && canMoveUp,
                modifier = Modifier.semantics { contentDescription = "Повысить приоритет" },
            ) { Text("↑") }
            TextButton(
                onClick = { onMove(1) },
                enabled = editable && canMoveDown,
                modifier = Modifier.semantics { contentDescription = "Понизить приоритет" },
            ) { Text("↓") }
            TextButton(onClick = onEdit, enabled = editable) { Text(editLabel) }
            TextButton(onClick = onRemove, enabled = editable) { Text(removeLabel) }
        }
    }
}
