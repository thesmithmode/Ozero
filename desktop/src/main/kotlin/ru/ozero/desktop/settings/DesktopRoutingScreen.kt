package ru.ozero.desktop.settings

import ru.ozero.app.ui.settings.engines.SINGBOX_BYEDPI_CHAIN_LABEL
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.engines.singbox.PROBE_HOSTS
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RoutingCheckResult
import ru.ozero.desktop.vpn.routing.RuleSetStatus
import ru.ozero.shared.routing.DesktopRoutingRegionBack
import ru.ozero.shared.routing.LocalRoutingRegionBack
import ru.ozero.shared.routing.RoutingGroupEditor
import ru.ozero.shared.routing.RoutingGroupEditorTags
import ru.ozero.shared.routing.RoutingGroupList
import ru.ozero.shared.routing.RoutingGroupRow
import ru.ozero.shared.routing.RoutingListField
import ru.ozero.shared.routing.RoutingPolicyDefaults
import ru.ozero.shared.routing.RoutingPresetButtons
import ru.ozero.shared.routing.RoutingPresetDialog
import ru.ozero.shared.routing.RoutingRegionSelector
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routing.RoutingRulePreviewLabels
import ru.ozero.shared.routing.RoutingTransferDialog
import ru.ozero.shared.routing.canApplyRoutingImport
import ru.ozero.shared.routing.routingEditorText
import ru.ozero.shared.routing.routingGroupSourceSummary
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingPolicyEditorTags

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
    if (removedDesktopEngine(action.engineId)) return DesktopStrings.get("desktop_tray_unavailable", languageTag)
    return when (action.kind) {
        RoutingGroupActionKind.AUTO -> label("auto")
        RoutingGroupActionKind.ENGINE -> "${label("engine")} ${desktopEngineLabel(action.engineId.orEmpty())}"
        RoutingGroupActionKind.DIRECT -> label("direct")
        RoutingGroupActionKind.BLOCK -> label("block")
    }
}

private val warpTransports = mapOf("warp" to "WARP", "masque" to "MASQUE")

internal fun desktopEngineLabel(id: String): String = when (id) {
    "singbox" -> "Sing-box"
    "opera" -> "Opera"
    "masque" -> "WARP (MASQUE)"
    "warp" -> "WARP"
    "fptn" -> "FPTN"
    "urnetwork" -> "URnetwork"
    "byedpi" -> "ByeDPI"
    "byedpi-singbox" -> SINGBOX_BYEDPI_CHAIN_LABEL
    else -> id
}

internal fun routingCheckMessage(result: RoutingCheckResult, config: RoutingConfig? = null): String {
    result.uncertainGroup?.let { group ->
        val index = config?.groups?.indexOfFirst { it.id == group.id } ?: -1
        val label = if (index >= 0) "Группа ${index + 1}: ${group.name}" else "Группа «${group.name}»"
        return "$label. Результат не определён по одному процессу. Нужны данные о соединении."
    }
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
    val sources = routingGroupSourceSummary(group) { key ->
        if (key == "uids") "UID" else DesktopStrings.get("desktop_route_$key", languageTag)
    }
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
    dnsPresetId: String? = null,
    onOpenDns: (() -> Unit)? = null,
) {
    var creating by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<DesktopRoutingGroupDraft?>(null) }
    var editingError by remember { mutableStateOf<String?>(null) }
    var editingDefaultsExpanded by remember { mutableStateOf(false) }
    var editingGroupsExpanded by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf<String?>(null) }
    var ruleSetRevision by remember { mutableStateOf(0) }
    val regionLanguageTag = LocalDesktopLanguageTag.current
    val editorNameField = remember { BringIntoViewRequester() }
    var editorOpenRequest by remember { mutableStateOf(0) }
    RevealRoutingEditor(editorOpenRequest, editing, editorNameField)
    Column(
        modifier = modifier.routingScreenScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val editingExisting = editing != null && !creating
        if (editingExisting) {
            TextButton(
                onClick = { editingDefaultsExpanded = !editingDefaultsExpanded },
                modifier = Modifier.testTag("desktop_routing_edit_defaults"),
            ) {
                Text(desktopString("desktop_route_default"))
            }
            TextButton(
                onClick = { editingGroupsExpanded = !editingGroupsExpanded },
                modifier = Modifier.testTag("desktop_routing_edit_groups"),
            ) {
                Text(desktopString("desktop_route_groups"))
            }
        } else {
            RoutingScreenHeader(state, error, editingError, importError, selectedMode, onModeChange)
            if (dnsPresetId != null && onOpenDns != null) {
                Card(Modifier.fillMaxWidth()) {
                    ru.ozero.desktop.DesktopDnsSettingsEntry(dnsPresetId, onOpenDns)
                }
            }
        }
        if (!editingExisting || editingDefaultsExpanded) {
            DefaultRouteCard(
                state = state,
                availableEngineIds = availableEngineIds,
                checker = checker,
                ruleSetRevision = ruleSetRevision,
                bypassLan = selectedMode == DesktopSplitTunnelMode.BYPASS_LAN,
            ) {
                creating = false
                editing = null
                editingError = null
            }
        }
        if (!editingExisting) RoutingRegionSection(state, regionLanguageTag)
        if (!editingExisting || editingGroupsExpanded) {
            RoutingGroupSection(
                state = state,
                editing = editing,
                editingError = editingError,
                onEdit = { group ->
                    if (creating || editing?.original != group) {
                        creating = false
                        editing = DesktopRoutingGroupDraft(group)
                        editingError = null
                        editingDefaultsExpanded = false
                        editingGroupsExpanded = false
                    }
                    editorOpenRequest++
                },
                onRemove = { group ->
                    state.remove(group.id)
                    if (editing?.original?.id == group.id && state.config.groups.none { it.id == group.id }) {
                        editing = null
                        editingError = null
                    }
                },
                onCreate = {
                    state.newDraft()?.let { draft ->
                        creating = true
                        editing = draft
                        editingError = null
                        editorOpenRequest++
                    }
                },
            )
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
                    editingError = saveDraft(state, draft, creating)
                    if (editingError == null) {
                        creating = false
                        editing = null
                    }
                },
            )
        }
        if (!editingExisting) {
            RoutingFooter(state, ruleSets, zone, onExport, importError, { importError = it }, { ruleSetRevision++ }) {
                creating = false
                editing = null
                editingError = null
            }
        }
    }
}

private fun Modifier.routingScreenScroll(scrollState: ScrollState): Modifier =
    fillMaxSize().verticalScroll(scrollState).padding(16.dp).testTag(DESKTOP_SPLIT_TUNNEL_SCROLL_TAG)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RevealRoutingEditor(
    editorOpenRequest: Int,
    editing: DesktopRoutingGroupDraft?,
    editorNameField: BringIntoViewRequester,
) {
    LaunchedEffect(editorOpenRequest) {
        if (editing != null) editorNameField.revealAfterLayout()
    }
}

@Composable
private fun RoutingFooter(
    state: DesktopRoutingEditorState,
    ruleSets: DesktopRuleSetStore,
    zone: ZoneId,
    onExport: (String) -> Unit,
    importError: String?,
    onImportError: (String?) -> Unit,
    onRuleSetChanged: () -> Unit,
    onImported: () -> Unit,
) {
    RuleSetsCard(state.config, ruleSets, zone, onRuleSetChanged)
    ImportExportCard(state, onExport, importError, onImportError, onImported)
    Text(
        desktopString("desktop_route_apply"),
        style = MaterialTheme.typography.bodySmall,
        color = OzeroDesktopPalette.Text2,
    )
}

@Composable
private fun RoutingGroupSection(
    state: DesktopRoutingEditorState,
    editing: DesktopRoutingGroupDraft?,
    editingError: String?,
    onEdit: (RoutingGroup) -> Unit,
    onRemove: (RoutingGroup) -> Unit,
    onCreate: () -> Unit,
) {
    SectionCard(desktopString("desktop_route_groups")) {
        val groups = state.config.groups
        RoutingGroupsHeading(groups.isEmpty())
        RoutingGroupList(groups) { item ->
            val group = item.group
            GroupRow(
                group = group,
                priority = item.index + 1,
                canMoveUp = item.canMoveUp,
                canMoveDown = item.canMoveDown,
                showDetails = item.showDetails,
                directAllowed = state.directAllowed,
                showDirectWarning = editing?.original?.id != group.id ||
                    editingError != DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE,
                onToggle = { state.setEnabled(group.id, it) },
                onMove = { state.move(group.id, it) },
                onEdit = { onEdit(group) },
                onRemove = { onRemove(group) },
            )
        }
        Button(
            onClick = onCreate,
            enabled = state.canAddGroup,
            modifier = Modifier.testTag(DesktopRoutingScreenTags.ADD_GROUP),
        ) {
            val label = desktopString("desktop_route_add")
            Text(if (state.canAddGroup) label else "$label (${groups.size}/${RoutingModelRules.MAX_GROUPS})")
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoutingRegionSection(state: DesktopRoutingEditorState, languageTag: String) {
    val back = remember { DesktopRoutingRegionBack() }
    val picker = remember { BringIntoViewRequester() }
    val expanded = back.dismiss != null
    LaunchedEffect(expanded) {
        // The inner country list cannot scroll the enclosing settings panel into view.
        if (expanded) picker.revealAfterLayout()
    }
    CompositionLocalProvider(LocalRoutingRegionBack provides back) {
        RoutingRegionSelector(
            config = state.config,
            directAllowed = state.directAllowed,
            enabled = !state.saving,
            onChange = { next ->
                state.applyImport(DesktopRegionProbeRules.afterRegionChange(state.config, next))
            },
            languageTag = languageTag,
            localizedText = { key -> DesktopStrings.get(key, languageTag) },
            modifier = Modifier.bringIntoViewRequester(picker).onPreviewKeyEvent(back::handle),
        )
    }
    if (state.linux) DesktopRegionProbeOption(state, languageTag)
}

@Composable
private fun DesktopRegionProbeOption(state: DesktopRoutingEditorState, languageTag: String) {
    val status = DesktopRegionProbeRules.status(state.config)
    if (status == DesktopRegionProbeRules.Status.NO_REGION) return
    val russian = languageTag.startsWith("ru", ignoreCase = true)
    Card(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("desktop_region_probe_option")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (russian) "Проверять интернет через VPN" else "Check internet through the VPN",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                if (russian) {
                    "Добавить редактируемую группу «Текущий движок» для точных доменов: " +
                        PROBE_HOSTS.joinToString(", ") + ". Правило действует для всех приложений. " +
                        "Более ранние правила сохраняют приоритет; при удалении региона неизменённая группа удаляется."
                } else {
                    "Add an editable Current engine group for these exact domains: " + PROBE_HOSTS.joinToString(", ") +
                        ". The rule applies to all applications. Earlier rules keep priority; removing the region " +
                        "removes the unchanged group."
                },
                style = MaterialTheme.typography.bodySmall,
            )
            if (status == DesktopRegionProbeRules.Status.CONFLICT || status == DesktopRegionProbeRules.Status.FULL) {
                Text(
                    if (russian) {
                        "Нельзя изменить настройку: проверьте существующую группу или лимит групп."
                    } else {
                        "Cannot change this setting: check the existing group or the group limit."
                    },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = status == DesktopRegionProbeRules.Status.ENABLED,
                onCheckedChange = { enabled ->
                    DesktopRegionProbeRules.change(state.config, enabled)?.let(state::applyImport)
                },
                enabled = !state.saving &&
                    status in setOf(DesktopRegionProbeRules.Status.AVAILABLE, DesktopRegionProbeRules.Status.ENABLED),
                modifier = Modifier.testTag("desktop_region_probe_toggle").semantics {
                    contentDescription =
                        if (russian) "Проверять интернет через VPN" else "Check internet through the VPN"
                },
            )
        }
    }
}

@Composable
private fun RoutingScreenHeader(
    state: DesktopRoutingEditorState,
    error: String?,
    editingError: String?,
    importError: String?,
    selectedMode: DesktopSplitTunnelMode,
    onModeChange: (DesktopSplitTunnelMode) -> Unit,
) {
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    DesktopSplitTunnelModeSelector(selectedMode, onModeChange)
    if (selectedMode == DesktopSplitTunnelMode.BYPASS_LAN && !state.config.privateDirect) {
        Text(
            desktopString("desktop_route_lan_conflict"),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
        if (!state.directAllowed) {
            TextButton(
                onClick = { state.setPrivateDirect(true) },
                enabled = !state.saving,
            ) { Text(desktopString("desktop_route_allow_lan")) }
        }
    }
    Text(
        desktopString("desktop_route_title"),
        style = MaterialTheme.typography.headlineSmall,
        modifier = Modifier.testTag(DesktopRoutingScreenTags.SCREEN),
    )
    state.error?.takeUnless { it == editingError || it == importError }
        ?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@Composable
private fun RoutingGroupsHeading(isEmpty: Boolean) {
    Text(
        desktopString("desktop_route_groups_hint"),
        style = MaterialTheme.typography.bodySmall,
        color = OzeroDesktopPalette.Text2,
    )
    if (isEmpty) {
        Text(desktopString("desktop_route_empty"), color = OzeroDesktopPalette.Text2)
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
private fun DefaultRouteCard(
    state: DesktopRoutingEditorState,
    availableEngineIds: List<String>,
    checker: DesktopRoutingChecker,
    ruleSetRevision: Int,
    bypassLan: Boolean,
    onPresetApplied: () -> Unit,
) {
    var pending by remember { mutableStateOf<Pair<Boolean, RoutingConfig>?>(null) }
    var presetError by remember { mutableStateOf<String?>(null) }
    val languageTag = LocalDesktopLanguageTag.current
    Text(
        desktopString("desktop_route_default_hint"),
        style = MaterialTheme.typography.bodySmall,
        color = OzeroDesktopPalette.Text2,
    )
    Text(desktopString("desktop_route_default"), style = MaterialTheme.typography.titleMedium)
    val currentLabel = DesktopStrings.get("routing_current_default", languageTag)
    val currentAction = routingActionLabel(state.config.finalAction, languageTag)
    Text("$currentLabel: $currentAction", style = MaterialTheme.typography.bodySmall)
    RoutingPolicyDefaults(
        config = state.config,
        engines = availableEngineIds.filterNot(::removedDesktopEngine),
        transports = warpTransports,
        directAllowed = state.directAllowed,
        actionLabel = { routingActionLabel(it, languageTag) },
        privateLabel = desktopString("desktop_route_private"),
        onFinalAction = { state.setFinal(it) },
        onDnsProvider = { state.setDnsProvider(it) },
        showDnsProvider = false,
        onPrivateDirect = { state.setPrivateDirect(it) },
        actionModifier = {
            Modifier.testTag(DesktopRoutingScreenTags.FINAL_ACTION + DesktopRoutingScreenTags.actionKey(it))
        },
        privateModifier = Modifier.testTag(DesktopRoutingScreenTags.PRIVATE_DIRECT),
    )
    RoutingPreviewCard(state.config, checker, ruleSetRevision, bypassLan)
    RoutingPresetButtons(
        russiaLabel = desktopString("desktop_route_russia"),
        fullLabel = desktopString("desktop_route_full"),
        russiaEnabled = state.directAllowed && !state.saving,
        fullEnabled = !state.saving,
        onRussia = {
            presetError = null
            pending = true to state.config
        },
        onFull = {
            presetError = null
            pending = false to state.config
        },
    )
    if (!state.directAllowed) {
        Text(
            desktopString("desktop_route_russia_windows_unavailable"),
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
    }
    pending?.let { (russia, original) ->
        RoutingPresetDialog(
            title = DesktopStrings.get("routing_preset_title", languageTag),
            description = DesktopStrings.get(
                if (russia) "routing_preset_russia_detail" else "routing_preset_full_detail", languageTag,
            ),
            confirm = DesktopStrings.get("routing_preset_confirm", languageTag),
            cancel = DesktopStrings.get("routing_preset_cancel", languageTag),
            onDismiss = {
                pending = null
                presetError = null
            },
            onConfirm = {
                if (state.config != original) {
                    presetError = DesktopStrings.get("routing_preset_changed", languageTag)
                } else {
                    val saved = if (russia) state.applyRussiaPreset() else state.applyFullTunnelPreset()
                    if (saved) {
                        pending = null
                        presetError = null
                        onPresetApplied()
                    } else {
                        presetError = state.error
                    }
                }
            },
            error = presetError,
        )
    }
}

@Composable
private fun ImportExportCard(
    state: DesktopRoutingEditorState,
    onExport: (String) -> Unit,
    importError: String?,
    onImportError: (String?) -> Unit,
    onImported: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var json by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<Pair<RoutingConfig, RoutingConfig>?>(null) }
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
                    val next = runCatching { state.prepareImport(json) }.getOrElse {
                        onImportError(routingFailureMessage(it, DesktopRoutingEditorState.INVALID_CHANGE))
                        return@Button
                    }
                    onImportError(null)
                    pending = state.config to next
                },
                modifier = Modifier.testTag(RoutingPolicyEditorTags.APPLY_IMPORT),
            ) { Text("Проверить импорт") }
        }
    }
    pending?.let { (previous, next) ->
        RoutingTransferDialog(
            title = "Заменить текущую политику?",
            message = if (canApplyRoutingImport(true, state.config, previous)) {
                "Все группы, маршрут по умолчанию и настройки DNS будут заменены. " +
                    "Несохранённые изменения редактора будут потеряны."
            } else {
                "Политика изменилась. Закройте окно и проверьте импорт заново."
            },
            confirmLabel = "Заменить",
            enabled = canApplyRoutingImport(true, state.config, previous),
            onDismiss = { pending = null },
            onConfirm = {
                if (!canApplyRoutingImport(true, state.config, previous)) return@RoutingTransferDialog
                if (state.applyImport(next)) {
                    onImportError(null)
                    expanded = false
                    json = ""
                    onImported()
                } else {
                    onImportError(state.error ?: DesktopRoutingEditorState.INVALID_CHANGE)
                    state.showMessage(null)
                }
                pending = null
            },
        )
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

@Composable
private fun GroupRow(
    group: RoutingGroup,
    priority: Int,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    showDetails: Boolean,
    directAllowed: Boolean,
    showDirectWarning: Boolean,
    onToggle: (Boolean) -> Unit,
    onMove: (Int) -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    val languageTag = LocalDesktopLanguageTag.current
    RoutingGroupRow(
        name = group.name,
        priority = desktopString("desktop_route_priority", priority),
        summary = when {
            !directAllowed && group.action.kind == RoutingGroupActionKind.DIRECT && showDirectWarning ->
                DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE
            showDetails -> routingGroupSummary(group, languageTag)
            else -> ""
        },
        enabled = group.enabled,
        canMoveUp = canMoveUp,
        canMoveDown = canMoveDown,
        editable = true,
        canEnable = !group.sources.isEmpty() && (directAllowed || group.action.kind != RoutingGroupActionKind.DIRECT),
        onToggle = onToggle,
        onMove = onMove,
        onEdit = onEdit,
        onRemove = onRemove,
        modifier = Modifier.testTag(DesktopRoutingScreenTags.GROUP + group.id),
        switchModifier = Modifier.testTag(DesktopRoutingScreenTags.GROUP_SWITCH + group.id),
        editLabel = desktopString("desktop_route_edit"),
        removeLabel = desktopString("domain_list_delete"),
    )
}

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
    val languageTag = LocalDesktopLanguageTag.current
    RoutingGroupEditor(
        draft = draft,
        availableEngineIds = availableEngineIds.filterNot(::removedDesktopEngine),
        transports = warpTransports,
        directAllowed = directAllowed,
        onDraftChange = onDraftChange,
        onCancel = onCancel,
        onSave = onSave,
        error = error,
        tags = RoutingGroupEditorTags(
            DesktopRoutingScreenTags.EDITOR,
            DesktopRoutingScreenTags.CATALOG_SEARCH,
            DesktopRoutingScreenTags.CATALOG_ENTRY,
        ),
        nameFieldModifier = nameFieldModifier,
        title = desktopString("desktop_route_group"),
        nameLabel = desktopString("desktop_route_name"),
        actionLabel = desktopString("desktop_route_action"),
        actionText = { routingActionLabel(it, languageTag) },
        languageTag = languageTag,
    ) {
        RoutingListField(routingEditorText("process_name", languageTag), draft.processNames) {
            onDraftChange(draft.copy(processNames = it))
        }
        RoutingListField(routingEditorText("process_path", languageTag), draft.processPaths) {
            onDraftChange(draft.copy(processPaths = it))
        }
        RoutingListField(routingEditorText("process_uid", languageTag), draft.userIds) {
            onDraftChange(draft.copy(userIds = it))
        }
        ProcessPicker(draft, runningProcesses, onDraftChange)
        Text(
            routingEditorText("process_help", languageTag),
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
    }
}

@Composable
private fun RoutingPreviewCard(
    config: RoutingConfig,
    checker: DesktopRoutingChecker,
    ruleSetRevision: Int,
    bypassLan: Boolean,
) {
    RoutingRulePreviewCard(
        config = config,
        preview = { current, value ->
            runCatching { desktopRoutingPreviewMessage(current, value, checker) }
                .getOrElse { it.message ?: "Не удалось проверить." }
        },
        previewKey = checker to ruleSetRevision,
        labels = RoutingRulePreviewLabels(
            title = "Проверить домен или процесс",
            description = "Проверка условий и порядка групп для домена или процесса. " +
                "Без DNS-запросов и подключения к сайту. Фактический маршрут зависит от движка и соединения." +
                if (bypassLan) " " + desktopString("desktop_route_lan_hint") else "",
            input = "Домен, имя процесса или путь",
            inputTag = DesktopRoutingScreenTags.CHECK_INPUT,
            resultTag = DesktopRoutingScreenTags.CHECK_RESULT,
        ),
    )
}

@Composable
private fun RuleSetsCard(
    config: RoutingConfig,
    store: DesktopRuleSetStore,
    zone: ZoneId,
    onRefresh: () -> Unit,
) {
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
                                "Обновлено списков: ${report.updated.size}"
                            } else {
                                val cacheIsFull = DesktopRuleSetStore.REMOTE_CACHE_FULL_MESSAGE in report.failed.values
                                val fullCache = if (cacheIsFull) {
                                    " ${DesktopRuleSetStore.REMOTE_CACHE_FULL_MESSAGE}"
                                } else {
                                    ""
                                }
                                "Обновлено: ${report.updated.size}, не удалось: " +
                                    "${report.failed.keys.joinToString(", ")}. Используются прежние версии.$fullCache"
                            }
                        },
                        onFailure = {
                            "Не удалось обновить списки. Проверьте доступ к каталогу списков правил."
                        },
                    )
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

private const val MAX_PROCESS_ROWS = 30

private fun saveDraft(
    state: DesktopRoutingEditorState,
    draft: DesktopRoutingGroupDraft,
    creating: Boolean,
): String? {
    if (!creating && state.config.groups.firstOrNull { it.id == draft.original.id } != draft.original) {
        return "Группа была изменена. Откройте её заново."
    }
    val group = runCatching { draft.toGroup(creating = creating) }.getOrElse {
        return if (it is RoutingDraftFailure) {
            it.message ?: DesktopRoutingEditorState.INVALID_CHANGE
        } else {
            routingFailureMessage(it, DesktopRoutingEditorState.INVALID_CHANGE)
        }
    }
    val saved = if (creating) state.insert(group) else state.update(group)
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
    var open by remember(draft.original.id) { mutableStateOf(false) }
    var processes by remember(draft.original.id) { mutableStateOf<List<DesktopRunningProcess>?>(null) }
    var failed by remember(draft.original.id) { mutableStateOf(false) }
    var processQuery by remember(draft.original.id) { mutableStateOf("") }
    LaunchedEffect(draft.original.id, open) {
        if (open) {
            try {
                processes = runInterruptible(Dispatchers.IO) { runningProcesses() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("Routing", "Read running processes", failure)
                failed = true
            }
        }
    }
    TextButton(onClick = {
        processes = null
        failed = false
        open = !open
    }) {
        Text(desktopString(if (open) "desktop_process_hide" else "desktop_process_pick"))
    }
    if (open && processes == null) {
        Text(desktopString(if (failed) "desktop_process_load_failed" else "a11y_loading"))
    }
    processes?.let { list ->
        OutlinedTextField(
            value = processQuery,
            onValueChange = { processQuery = it },
            label = { Text(desktopString("desktop_process_search")) },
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
        selected.forEach { name ->
            TextButton(
                onClick = { onDraftChange(draft.copy(processNames = (selected - name).joinToString("\n"))) },
                modifier = Modifier.testTag("desktop_routing_selected_process_$name"),
            ) {
                Checkbox(checked = true, onCheckedChange = null)
                Text(name)
            }
        }
        val query = processQuery.trim()
        val filtered = list.filter {
            it.name !in selected &&
                (it.name.contains(query, ignoreCase = true) || it.path.contains(query, ignoreCase = true))
        }
        filtered.take(MAX_PROCESS_ROWS).forEach { process ->
            TextButton(onClick = { onDraftChange(draft.toggleProcess(process)) }) {
                Checkbox(checked = false, onCheckedChange = null)
                Text("${process.name} — ${process.path}")
            }
        }
        if (filtered.isEmpty()) Text("Процессы не найдены", color = OzeroDesktopPalette.Text2)
    }
}
