package ru.ozero.desktop.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RoutingCheckResult
import ru.ozero.desktop.vpn.routing.RuleSetStatus
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingPolicyEditorTags
import ru.ozero.shared.routingui.RuleSetCatalog

internal object DesktopRoutingScreenTags {
    const val SCREEN = "desktop_routing_screen"
    const val GROUP = "desktop_routing_group_"
    const val GROUP_SWITCH = "desktop_routing_group_switch_"
    const val PRIVATE_DIRECT = "desktop_routing_private_direct"
    const val EDITOR = "desktop_routing_editor"
    const val CATALOG_SEARCH = "desktop_routing_catalog_search"
    const val CHECK_INPUT = "desktop_routing_check_input"
    const val CHECK_RESULT = "desktop_routing_check_result"
    const val RULE_SETS = "desktop_routing_rule_sets"
    const val ADD_GROUP = "desktop_routing_add_group"
    const val CATALOG_ENTRY = "desktop_routing_catalog_"
    const val FINAL_ACTION = "desktop_routing_final_"

    fun actionKey(action: RoutingGroupAction): String =
        action.engineId?.let { "engine_$it" } ?: action.kind.name.lowercase()
}

/** What «Проверить домен/процесс» runs; it may start sing-box, so the screen calls it off the UI thread. */
internal fun interface DesktopRoutingChecker {
    fun check(config: RoutingConfig, value: String): RoutingCheckResult
}

internal fun routingActionLabel(action: RoutingGroupAction, languageTag: String = "ru"): String {
    fun label(key: String) = DesktopStrings.get("desktop_route_$key", languageTag)
    return when (action.kind) {
        RoutingGroupActionKind.AUTO -> label("auto")
        RoutingGroupActionKind.ENGINE -> "${label("engine")} ${desktopEngineLabel(action.engineId.orEmpty())}"
        RoutingGroupActionKind.DIRECT -> label("direct")
        RoutingGroupActionKind.BLOCK -> label("block")
    }
}

internal fun desktopEngineLabel(id: String): String = when (id) {
    "singbox" -> "Sing-box"
    "opera" -> "Opera"
    "masque" -> "MASQUE"
    "masterdns" -> "MasterDNS"
    "warp" -> "WARP"
    "fptn" -> "FPTN"
    "urnetwork" -> "URnetwork"
    "byedpi-singbox" -> "ByeDPI → Sing-box"
    else -> id
}

internal fun routingCheckMessage(result: RoutingCheckResult, config: RoutingConfig? = null): String {
    val target = routingActionLabel(result.action)
    val head =
        result.group?.let { "Группа «${it.name}» → $target" }
            ?: "Ни одна группа не совпала → маршрут по умолчанию: $target"
    val missing = result.missingRuleSets.takeIf { it.isNotEmpty() }
        ?.let { "\nНе загружены списки: ${it.joinToString(", ")} — нажмите «Обновить»." }
    val priority = result.group?.let { matched -> config?.groups?.indexOfFirst { it.id == matched.id } }
    val detail = if (priority != null && priority >= 0) "\nПервое совпадение, приоритет ${priority + 1}" else ""
    return head + detail + missing.orEmpty()
}

internal fun routingGroupSummary(group: RoutingGroup, languageTag: String = "ru"): String {
    fun label(key: String) = DesktopStrings.get("desktop_route_$key", languageTag)
    val s = group.sources
    val parts = buildList {
        if (s.ruleSets.isNotEmpty() ||
            s.remoteRuleSets.isNotEmpty()
        ) {
            add("${label("sets")}: ${s.ruleSets.size + s.remoteRuleSets.size}")
        }
        val domains = s.domains.size + s.domainSuffixes.size + s.domainKeywords.size + s.domainRegexes.size
        if (domains > 0) add("${label("domains")}: $domains")
        if (s.ipCidrs.isNotEmpty()) add("${label("subnets")}: ${s.ipCidrs.size}")
        if (s.ports.isNotEmpty() || s.portRanges.isNotEmpty()) {
            add("${label("ports")}: ${s.ports.size + s.portRanges.size}")
        }
        if (s.processNames.isNotEmpty() ||
            s.processPaths.isNotEmpty()
        ) {
            add("${label("processes")}: ${s.processNames.size + s.processPaths.size}")
        }
        if (s.userIds.isNotEmpty()) add("UID: ${s.userIds.size}")
        if (s.networks.isNotEmpty() ||
            s.protocols.isNotEmpty()
        ) {
            add("${label("protocols")}: ${s.networks.size + s.protocols.size}")
        }
    }
    val sources = parts.joinToString(", ").ifEmpty { label("empty_source") }
    return "${routingActionLabel(group.action, languageTag)} · $sources"
}

private val ruleSetDateFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun DesktopRoutingScreen(
    state: DesktopRoutingEditorState,
    availableEngineIds: List<String>,
    ruleSets: DesktopRuleSetStore,
    checker: DesktopRoutingChecker,
    runningProcesses: () -> List<DesktopRunningProcess>,
    selectedMode: DesktopSplitTunnelMode,
    onModeChange: (DesktopSplitTunnelMode) -> Unit,
    onExport: (String) -> Unit,
    error: String? = null,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    zone: ZoneId = ZoneId.systemDefault(),
) {
    var creating by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<DesktopRoutingGroupDraft?>(null) }
    var editingError by remember { mutableStateOf<String?>(null) }
    var importError by remember { mutableStateOf<String?>(null) }
    val editorNameField = remember { BringIntoViewRequester() }
    var editorOpenRequest by remember { mutableStateOf(0) }
    LaunchedEffect(editorOpenRequest) {
        if (editing != null) editorNameField.revealAfterLayout()
    }
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(
            scrollState,
        ).padding(16.dp).testTag(DESKTOP_SPLIT_TUNNEL_SCROLL_TAG),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        DesktopSplitTunnelModeSelector(selectedMode, onModeChange)
        Text(
            desktopString("desktop_route_title"),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.testTag(DesktopRoutingScreenTags.SCREEN),
        )
        state.error?.takeUnless { it == editingError || it == importError }
            ?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        DefaultRouteCard(state, availableEngineIds)
        SectionCard(desktopString("desktop_route_groups")) {
            Text(
                desktopString("desktop_route_groups_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
            val groups = state.config.groups
            if (groups.isEmpty()) {
                Text(
                    desktopString("desktop_route_empty"),
                    color = OzeroDesktopPalette.Text2,
                )
            }
            groups.forEachIndexed { index, group ->
                GroupRow(
                    group = group,
                    priority = index + 1,
                    last = index == groups.lastIndex,
                    onToggle = { state.setEnabled(group.id, it) },
                    onMove = { state.move(group.id, it) },
                    onEdit = {
                        if (creating || editing?.original?.id != group.id) {
                            creating = false
                            editing = DesktopRoutingGroupDraft(group)
                            editingError = null
                        }
                        editorOpenRequest++
                    },
                    onRemove = {
                        state.remove(group.id)
                        if (editing?.original?.id == group.id) {
                            editing = null
                            editingError = null
                        }
                    },
                )
            }
            Button(
                onClick = {
                    creating = true
                    editing = state.newDraft()
                    editingError = null
                    editorOpenRequest++
                },
                modifier = Modifier.testTag(DesktopRoutingScreenTags.ADD_GROUP),
            ) { Text(desktopString("desktop_route_add")) }
        }
        editing?.let { draft ->
            GroupEditor(
                draft = draft,
                nameFieldModifier = Modifier.bringIntoViewRequester(editorNameField),
                availableEngineIds = availableEngineIds,
                directAllowed = state.directAllowed,
                runningProcesses = runningProcesses,
                onDraftChange = {
                    editing = it
                    editingError = null
                },
                error = editingError,
                onCancel = {
                    editing = null
                    editingError = null
                },
                onSave = {
                    editingError = saveDraft(state, draft, creating) { creating = false }
                    if (editingError == null) editing = null
                },
            )
        }
        RoutingCheckAndRuleSets(state.config, checker, ruleSets, zone)
        ImportExportCard(state, onExport, importError) { importError = it }
        Text(
            desktopString("desktop_route_apply"),
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
private suspend fun BringIntoViewRequester.revealAfterLayout() {
    // The editor is inserted during composition and needs a layout pass first.
    withFrameNanos { }
    withFrameNanos { }
    bringIntoView()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DefaultRouteCard(state: DesktopRoutingEditorState, availableEngineIds: List<String>) {
    SectionCard(desktopString("desktop_route_default")) {
        Text(
            desktopString("desktop_route_default_hint"),
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
        ActionChips(
            state.config.finalAction,
            availableEngineIds,
            state.directAllowed,
            tagPrefix = DesktopRoutingScreenTags.FINAL_ACTION,
        ) {
            state.setFinal(it)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(desktopString("desktop_route_private"), modifier = Modifier.weight(1f))
            Switch(
                checked = state.config.privateDirect,
                enabled = state.directAllowed,
                onCheckedChange = { state.setPrivateDirect(it) },
                modifier = Modifier.testTag(DesktopRoutingScreenTags.PRIVATE_DIRECT),
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.directAllowed) {
                TextButton(onClick = { state.applyRussiaPreset() }) { Text(desktopString("desktop_route_russia")) }
            }
            TextButton(onClick = { state.applyFullTunnelPreset() }) { Text(desktopString("desktop_route_full")) }
        }
    }
}

@Composable
private fun ImportExportCard(
    state: DesktopRoutingEditorState,
    onExport: (String) -> Unit,
    importError: String?,
    onImportError: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var json by remember { mutableStateOf("") }
    SectionCard("Импорт и экспорт") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                expanded = !expanded
                if (!expanded) onImportError(null)
            }, modifier = Modifier.testTag(RoutingPolicyEditorTags.IMPORT)) {
                Text("Импортировать")
            }
            TextButton(onClick = {
                onExport(state.exportJson())
            }, modifier = Modifier.testTag(RoutingPolicyEditorTags.EXPORT)) {
                Text("Экспортировать")
            }
        }
        if (expanded) {
            OutlinedTextField(
                value = json,
                onValueChange = {
                    json = it
                    onImportError(null)
                },
                isError = importError != null,
                supportingText = { importError?.let { Text(it) } },
                label = { Text("Вставьте JSON правил маршрутизации") },
                modifier = Modifier.fillMaxWidth().testTag(RoutingPolicyEditorTags.IMPORT_JSON),
                minLines = 3,
            )
            Button(
                enabled = json.isNotBlank(),
                onClick = {
                    if (state.importJson(json)) {
                        onImportError(null)
                        expanded = false
                    } else {
                        onImportError(state.error ?: DesktopRoutingEditorState.INVALID_CHANGE)
                        state.showMessage(null)
                    }
                },
                modifier = Modifier.testTag(RoutingPolicyEditorTags.APPLY_IMPORT),
            ) { Text("Применить импорт") }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActionChips(
    selected: RoutingGroupAction,
    engines: List<String>,
    directAllowed: Boolean,
    tagPrefix: String? = null,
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
                label = {
                    val label = when (action.kind) {
                        RoutingGroupActionKind.AUTO -> desktopString("desktop_route_auto")
                        RoutingGroupActionKind.ENGINE ->
                            "${desktopString("desktop_route_engine")} ${desktopEngineLabel(action.engineId.orEmpty())}"
                        RoutingGroupActionKind.DIRECT -> desktopString("desktop_route_direct")
                        RoutingGroupActionKind.BLOCK -> desktopString("desktop_route_block")
                    }
                    Text(label)
                },
                modifier =
                tagPrefix?.let { Modifier.testTag(it + DesktopRoutingScreenTags.actionKey(action)) } ?: Modifier,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GroupRow(
    group: RoutingGroup,
    priority: Int,
    last: Boolean,
    onToggle: (Boolean) -> Unit,
    onMove: (Int) -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().testTag(DesktopRoutingScreenTags.GROUP + group.id),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(desktopString("desktop_route_priority", priority), style = MaterialTheme.typography.labelSmall)
                Text(group.name, fontWeight = FontWeight.Medium)
                Text(
                    routingGroupSummary(group, LocalDesktopLanguageTag.current),
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text2,
                )
            }
            Switch(
                checked = group.enabled,
                onCheckedChange = onToggle,
                modifier = Modifier.testTag(DesktopRoutingScreenTags.GROUP_SWITCH + group.id),
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { onMove(-1) }, enabled = priority > 1) { Text("↑") }
            TextButton(onClick = { onMove(1) }, enabled = !last) { Text("↓") }
            TextButton(onClick = onEdit) { Text(desktopString("desktop_route_edit")) }
            TextButton(onClick = onRemove) { Text(desktopString("domain_list_delete")) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GroupEditor(
    draft: DesktopRoutingGroupDraft,
    nameFieldModifier: Modifier,
    availableEngineIds: List<String>,
    directAllowed: Boolean,
    runningProcesses: () -> List<DesktopRunningProcess>,
    onDraftChange: (DesktopRoutingGroupDraft) -> Unit,
    error: String?,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    var catalogQuery by remember { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth().testTag(DesktopRoutingScreenTags.EDITOR)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                desktopString("desktop_route_group"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            OutlinedTextField(
                value = draft.name,
                onValueChange = { onDraftChange(draft.copy(name = it)) },
                label = { Text(desktopString("desktop_route_name")) },
                singleLine = true,
                modifier = nameFieldModifier.fillMaxWidth(),
            )
            Text(desktopString("desktop_route_action"))
            ActionChips(
                RoutingGroupAction(draft.actionKind, draft.engineId),
                availableEngineIds,
                directAllowed,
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
            Text("Списки правил")
            OutlinedTextField(
                value = catalogQuery,
                onValueChange = { catalogQuery = it },
                label = { Text("Поиск по каталогу") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag(DesktopRoutingScreenTags.CATALOG_SEARCH),
            )
            val matches = RuleSetCatalog.search(catalogQuery)
            val shown = (
                matches.filter {
                    it.id in draft.ruleSets
                } + matches.filterNot { it.id in draft.ruleSets }
                ).take(MAX_CATALOG_ROWS)
            shown.forEach { entry ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = entry.id in draft.ruleSets,
                        onCheckedChange = { onDraftChange(draft.toggleRuleSet(entry.id)) },
                        modifier = Modifier.testTag(DesktopRoutingScreenTags.CATALOG_ENTRY + entry.id),
                    )
                    Text("${entry.title} (${entry.id})", style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (matches.size > shown.size) {
                Text(
                    "Ещё ${matches.size - shown.size} — уточните поиск",
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text2,
                )
            }
            ListField("Домены (точное совпадение)", draft.domains) { onDraftChange(draft.copy(domains = it)) }
            ListField("Домены с поддоменами", draft.domainSuffixes) { onDraftChange(draft.copy(domainSuffixes = it)) }
            ListField("Ключевые слова в домене", draft.domainKeywords) {
                onDraftChange(draft.copy(domainKeywords = it))
            }
            ListField("Регулярные выражения", draft.domainRegexes) { onDraftChange(draft.copy(domainRegexes = it)) }
            ListField("IP-адреса и подсети", draft.ipCidrs) { onDraftChange(draft.copy(ipCidrs = it)) }
            ListField("Порты (443 или 1000:2000)", draft.ports) { onDraftChange(draft.copy(ports = it)) }
            ListField("Процессы (имя файла)", draft.processNames) { onDraftChange(draft.copy(processNames = it)) }
            ListField("Процессы (полный путь)", draft.processPaths) { onDraftChange(draft.copy(processPaths = it)) }
            ListField("UID пользователей Linux", draft.userIds) { onDraftChange(draft.copy(userIds = it)) }
            ProcessPicker(draft, runningProcesses, onDraftChange)
            Text(
                "Правила по процессам работают для программ текущего пользователя; службы других пользователей " +
                    "выбирайте по UID.",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onSave) { Text("Сохранить") }
                TextButton(onClick = onCancel) { Text("Отмена") }
            }
        }
    }
}

@Composable
private fun ListField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        minLines = 1,
        maxLines = 6,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun RoutingCheckAndRuleSets(
    config: RoutingConfig,
    checker: DesktopRoutingChecker,
    ruleSets: DesktopRuleSetStore,
    zone: ZoneId,
) {
    var ruleSetRevision by remember { mutableStateOf(0) }
    CheckCard(config, checker, ruleSetRevision)
    RuleSetsCard(config, ruleSets, zone) { ruleSetRevision++ }
}

@Composable
private fun CheckCard(config: RoutingConfig, checker: DesktopRoutingChecker, ruleSetRevision: Int) {
    var input by remember { mutableStateOf("") }
    SectionCard("Проверить домен или процесс") {
        OutlinedTextField(
            value = input,
            onValueChange = { input = it },
            label = { Text("Домен, имя процесса или путь") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag(DesktopRoutingScreenTags.CHECK_INPUT),
        )
        key(input, config, checker, ruleSetRevision) {
            val scope = rememberCoroutineScope()
            var result by remember { mutableStateOf<String?>(null) }
            var busy by remember { mutableStateOf(false) }
            Button(
                enabled = !busy && input.isNotBlank(),
                onClick = {
                    busy = true
                    val value = input
                    scope.launch {
                        result = withContext(Dispatchers.IO) {
                            runCatching { routingCheckMessage(checker.check(config, value), config) }
                                .getOrElse { it.message ?: "Не удалось проверить." }
                        }
                        busy = false
                    }
                },
            ) { Text("Проверить") }
            result?.let { Text(it, modifier = Modifier.testTag(DesktopRoutingScreenTags.CHECK_RESULT)) }
        }
    }
}

@Composable
private fun RuleSetsCard(
    config: RoutingConfig,
    store: DesktopRuleSetStore,
    zone: ZoneId,
    onRefresh: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var statuses by remember(config) { mutableStateOf(runCatching { store.status(config) }.getOrDefault(emptyList())) }
    var lastUpdate by remember { mutableStateOf(runCatching { store.lastUpdate() }.getOrNull()) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    SectionCard("Списки правил") {
        Text(
            lastUpdate?.let { "Обновлены: ${ruleSetDateFormat.format(it.atZone(zone))}" }
                ?: "Ещё не обновлялись — используются списки из пакета.",
            modifier = Modifier.testTag(DesktopRoutingScreenTags.RULE_SETS),
        )
        Text(ruleSetSummary(statuses), style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Скрыть списки" else "Показать списки") }
        if (expanded) {
            statuses.forEach { status ->
                Text(ruleSetStatusLine(status), style = MaterialTheme.typography.bodySmall)
            }
        }
        Button(
            enabled = !busy,
            onClick = {
                busy = true
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) { runCatching { store.update(config) } }
                    message = outcome.fold(
                        onSuccess = { report ->
                            if (report.failed.isEmpty()) {
                                "Обновлено списков: ${report.updated.size}"
                            } else {
                                "Обновлено: ${report.updated.size}, не удалось: ${report.failed.keys.joinToString(", ")}. Используются прежние версии."
                            }
                        },
                        onFailure = {
                            "Не удалось обновить списки. Проверьте доступ к каталогу списков правил."
                        },
                    )
                    statuses = runCatching { store.status(config) }.getOrDefault(statuses)
                    lastUpdate = runCatching { store.lastUpdate() }.getOrNull()
                    onRefresh()
                    busy = false
                }
            },
        ) { Text(if (busy) "Обновление…" else "Обновить") }
        message?.let { Text(it) }
    }
}

internal fun ruleSetSummary(statuses: List<RuleSetStatus>): String {
    val counts = statuses.groupingBy { it.source }.eachCount()
    val cached = counts[RuleSetStatus.Source.CACHE] ?: 0
    val packaged = counts[RuleSetStatus.Source.PACKAGE] ?: 0
    val missing = counts[RuleSetStatus.Source.MISSING] ?: 0
    return "Загружено: $cached, из пакета: $packaged, нет: $missing"
}

internal fun ruleSetStatusLine(status: RuleSetStatus): String {
    val source = when (status.source) {
        RuleSetStatus.Source.CACHE -> "загружен"
        RuleSetStatus.Source.PACKAGE -> "из пакета"
        RuleSetStatus.Source.MISSING -> "не загружен"
    }
    val size = status.sizeBytes?.let { " · ${(it + 1023) / 1024} КБ" }.orEmpty()
    return "${status.title}: $source$size"
}

private const val MAX_CATALOG_ROWS = 12
private const val MAX_PROCESS_ROWS = 30

private fun saveDraft(
    state: DesktopRoutingEditorState,
    draft: DesktopRoutingGroupDraft,
    creating: Boolean,
    onInserted: () -> Unit,
): String? {
    val group = runCatching { draft.toGroup() }.getOrElse {
        return if (it is RoutingDraftFailure) {
            it.message ?: DesktopRoutingEditorState.INVALID_CHANGE
        } else {
            routingFailureMessage(it, DesktopRoutingEditorState.INVALID_CHANGE)
        }
    }
    val saved = if (creating) state.insert(group) else state.update(group)
    if (creating && state.config.groups.contains(group)) onInserted()
    if (saved) return null
    val error = state.error ?: DesktopRoutingEditorState.INVALID_CHANGE
    state.showMessage(null)
    return error
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProcessPicker(
    draft: DesktopRoutingGroupDraft,
    runningProcesses: () -> List<DesktopRunningProcess>,
    onDraftChange: (DesktopRoutingGroupDraft) -> Unit,
) {
    var processes by remember { mutableStateOf<List<DesktopRunningProcess>?>(null) }
    var processQuery by remember { mutableStateOf("") }
    TextButton(onClick = { processes = if (processes == null) runningProcesses() else null }) {
        Text(if (processes == null) "Выбрать из запущенных процессов" else "Скрыть список процессов")
    }
    processes?.let { list ->
        OutlinedTextField(
            value = processQuery,
            onValueChange = { processQuery = it },
            label = { Text("Поиск процесса") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        val selected = draft.selectedProcesses
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { processQuery = "" }, enabled = processQuery.isNotEmpty()) {
                Text("Сбросить поиск")
            }
            TextButton(
                onClick = { onDraftChange(draft.copy(processNames = "")) },
                enabled = selected.isNotEmpty(),
            ) { Text("Очистить выбор") }
        }
        Text("Выбрано имён процессов: ${selected.size}")
        val query = processQuery.trim()
        val filtered = list.filter {
            it.name.contains(query, ignoreCase = true) || it.path.contains(query, ignoreCase = true)
        }
        filtered.take(MAX_PROCESS_ROWS).forEach { process ->
            TextButton(onClick = { onDraftChange(draft.toggleProcess(process)) }) {
                Checkbox(checked = process.name in selected, onCheckedChange = null)
                Text("${process.name} — ${process.path}")
            }
        }
        if (filtered.isEmpty()) Text("Процессы не найдены", color = OzeroDesktopPalette.Text2)
    }
}
