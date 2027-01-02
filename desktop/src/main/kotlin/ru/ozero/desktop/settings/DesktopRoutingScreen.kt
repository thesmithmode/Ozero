package ru.ozero.desktop.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
import ru.ozero.desktop.engines.singbox.PROBE_HOSTS
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RoutingCheckResult
import ru.ozero.shared.routing.DesktopRoutingRegionBack
import ru.ozero.shared.routing.LocalRoutingRegionBack
import ru.ozero.shared.routing.RoutingGroupEditorTags
import ru.ozero.shared.routing.RoutingGroupListItem
import ru.ozero.shared.routing.RoutingPolicyDefaultLabels
import ru.ozero.shared.routing.RoutingPolicyDefaultOptions
import ru.ozero.shared.routing.RoutingDraftFeedback
import ru.ozero.shared.routing.RoutingPolicyDraftState
import ru.ozero.shared.routing.RoutingPolicyGroupActions
import ru.ozero.shared.routing.RoutingPolicyGroupLabels
import ru.ozero.shared.routing.RoutingPolicyGroupOptions
import ru.ozero.shared.routing.RoutingPolicyPresetLabels
import ru.ozero.shared.routing.RoutingPolicyPresetOptions
import ru.ozero.shared.routing.RoutingPolicyScreen
import ru.ozero.shared.routing.RoutingPolicyScreenSlots
import ru.ozero.shared.routing.RoutingRegionSelector
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routing.RoutingRulePreviewLabels
import ru.ozero.shared.routing.RoutingImportConfirmation
import ru.ozero.shared.routing.canApplyRoutingImport
import ru.ozero.shared.routing.routingEditorText
import ru.ozero.shared.routingui.RoutingConfig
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

private val warpTransports = mapOf("warp" to "WARP", "masque" to "MASQUE")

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
    val editor = remember { RoutingPolicyDraftState() }
    val editing = editor.draft
    val editingError = (editor.feedback as? RoutingDraftFeedback.Message)?.value
    var importError by remember { mutableStateOf<String?>(null) }
    var ruleSetRevision by remember { mutableStateOf(0) }
    val regionLanguageTag = LocalDesktopLanguageTag.current
    val editorNameField = remember { BringIntoViewRequester() }
    RevealRoutingEditor(editor.openRequest, editing, editorNameField)
    RoutingPolicyScreen(
        modifier = modifier.routingScreenScroll(scrollState),
        config = state.config,
        enabled = !state.saving,
        editor = editor,
        nameFieldModifier = Modifier.bringIntoViewRequester(editorNameField),
        defaults = desktopRoutingDefaults(state, availableEngineIds, regionLanguageTag),
        presets = desktopRoutingPresets(state, editor, regionLanguageTag),
        groups = RoutingPolicyGroupOptions(
            engines = availableEngineIds.filterNot(::removedDesktopEngine),
            directAllowed = state.directAllowed,
            languageTag = regionLanguageTag,
            labels = RoutingPolicyGroupLabels(
                heading = desktopString("routing_groups_heading"),
                add = desktopString("routing_groups_add"),
                priority = { DesktopStrings.get("routing_groups_priority", regionLanguageTag, it) },
                summary = { item ->
                    desktopRoutingGroupSummary(item, state, editing?.original?.id, editingError, regionLanguageTag)
                },
                action = { routingActionLabel(it, regionLanguageTag) },
                editorTitle = desktopString("routing_group_editor_title"),
                name = desktopString("routing_group_name"),
                actionTitle = desktopString("routing_group_action"),
                edit = desktopString("routing_group_edit"),
                remove = desktopString("domain_list_delete"),
            ),
            canEnable = {
                !it.sources.isEmpty() && (state.directAllowed || it.action.kind != RoutingGroupActionKind.DIRECT)
            },
            groupTag = { DesktopRoutingScreenTags.GROUP + it },
            switchTag = { DesktopRoutingScreenTags.GROUP_SWITCH + it },
            addTag = DesktopRoutingScreenTags.ADD_GROUP,
            editorTags = RoutingGroupEditorTags(
                DesktopRoutingScreenTags.EDITOR,
                DesktopRoutingScreenTags.CATALOG_SEARCH, DesktopRoutingScreenTags.CATALOG_ENTRY,
            ),
            transports = warpTransports,
            errorText = { routingFeedbackText(it, regionLanguageTag) },
        ),
        actions = desktopRoutingGroupActions(state, editor, regionLanguageTag),
        slots = RoutingPolicyScreenSlots(
            header = { RoutingScreenHeader(state, error, editingError, importError, selectedMode) },
            preview = { RoutingPreviewCard(state.config, checker, ruleSetRevision) },
            platformFields = { draft, change -> DesktopProcessFields(draft, runningProcesses, change) },
            footer = {
                DesktopRoutingScreenFooter(
                    state, selectedMode, onModeChange, dnsPresetId, onOpenDns, regionLanguageTag,
                    ruleSets, zone, onExport, importError, { importError = it }, { ruleSetRevision++ }, editor,
                )
            },
        ),
    )
}

private fun desktopRoutingDefaults(
    state: DesktopRoutingEditorState,
    availableEngineIds: List<String>,
    language: String,
) = RoutingPolicyDefaultOptions(
    engines = availableEngineIds.filterNot(::removedDesktopEngine),
    transports = warpTransports,
    directAllowed = state.directAllowed,
    actionLabel = { routingActionLabel(it, language) },
    labels = RoutingPolicyDefaultLabels(
        heading = routingEditorText("policy_default", language),
        privateLabel = routingEditorText("policy_private", language),
    ),
    onFinalAction = { state.setFinal(it) },
    onDnsProvider = { state.setDnsProvider(it) },
    onPrivateDirect = { state.setPrivateDirect(it) },
    actionModifier = {
        Modifier.testTag(DesktopRoutingScreenTags.FINAL_ACTION + DesktopRoutingScreenTags.actionKey(it))
    },
    privateModifier = Modifier.testTag(DesktopRoutingScreenTags.PRIVATE_DIRECT),
)

private fun desktopRoutingGroupSummary(
    item: RoutingGroupListItem,
    state: DesktopRoutingEditorState,
    editingId: String?,
    editingError: String?,
    language: String,
): String {
    val group = item.group
    return when {
        !state.directAllowed &&
            group.action.kind == RoutingGroupActionKind.DIRECT &&
            (editingId != group.id || editingError != DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE) ->
            routingFeedbackText(DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE, language)
        item.showDetails -> routingGroupSummary(group, language)
        else -> ""
    }
}

private fun desktopRoutingGroupActions(
    state: DesktopRoutingEditorState,
    editor: RoutingPolicyDraftState,
    language: String,
) = RoutingPolicyGroupActions(
    onToggle = { group, value -> state.setEnabled(group.id, value) },
    onMove = { group, delta -> state.move(group.id, delta) },
    onRemove = { group ->
        state.remove(group.id)
        state.config.groups.none { it.id == group.id }
    },
    onSave = { draft, isCreating ->
        val error = saveDraft(state, draft, isCreating, language)
        editor.fail(error)
        if (error == null) editor.cancel()
    },
)

private fun desktopRoutingPresets(
    state: DesktopRoutingEditorState,
    editor: RoutingPolicyDraftState,
    language: String,
) = RoutingPolicyPresetOptions(
    enabled = !state.saving,
    russiaEnabled = state.directAllowed,
    rejectChanged = true,
    labels = RoutingPolicyPresetLabels(
        russia = routingEditorText("policy_russia", language),
        full = routingEditorText("policy_full", language),
        title = routingEditorText("policy_preset_title", language),
        russiaDetail = routingEditorText("policy_preset_russia_detail", language),
        fullDetail = routingEditorText("policy_preset_full_detail", language),
        confirm = routingEditorText("policy_replace", language),
        cancel = routingEditorText("cancel", language),
        changed = routingEditorText("policy_preset_changed", language),
    ),
    onApply = { russia ->
        val saved = if (russia) state.applyRussiaPreset() else state.applyFullTunnelPreset()
        if (saved) {
            editor.cancel()
            null
        } else {
            routingFeedbackText(state.error ?: DesktopRoutingEditorState.INVALID_CHANGE, language)
        }
    },
)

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
    val title = routingEditorText("probe", languageTag)
    val details = routingEditorText("probe_details", languageTag).replace("{hosts}", PROBE_HOSTS.joinToString(", "))
    val conflict = routingEditorText("probe_conflict", languageTag)
    Card(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("desktop_region_probe_option")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                details,
                style = MaterialTheme.typography.bodySmall,
            )
            if (status == DesktopRegionProbeRules.Status.CONFLICT || status == DesktopRegionProbeRules.Status.FULL) {
                Text(
                    conflict,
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
                    contentDescription = title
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
) {
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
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
    state.error?.takeUnless { it == editingError || it == importError }
        ?.let {
            Text(routingFeedbackText(it, LocalDesktopLanguageTag.current), color = MaterialTheme.colorScheme.error)
        }
}

@OptIn(ExperimentalFoundationApi::class)
private suspend fun BringIntoViewRequester.revealAfterLayout() {
    // The editor is inserted during composition and needs a layout pass first.
    withFrameNanos { }
    withFrameNanos { }
    bringIntoView()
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
    val language = LocalDesktopLanguageTag.current
    fun text(key: String) = routingEditorText(key, language)
    val importLabel = text("import")
    val exportLabel = text("export")
    val pasteLabel = text("paste")
    val checkLabel = text("check")
    SectionCard(text("transfer")) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                expanded = !expanded
                if (!expanded) onImportError(null)
            }, modifier = Modifier.testTag(RoutingPolicyEditorTags.IMPORT)) {
                Text(importLabel)
            }
            TextButton(onClick = {
                onExport(state.exportJson())
            }, modifier = Modifier.testTag(RoutingPolicyEditorTags.EXPORT)) {
                Text(exportLabel)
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
                supportingText = { importError?.let { Text(routingFeedbackText(it, language)) } },
                label = { Text(pasteLabel) },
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
            ) { Text(checkLabel) }
        }
    }
    pending?.let { (previous, next) ->
        RoutingImportConfirmation(
            languageTag = language,
            enabled = canApplyRoutingImport(!state.saving, state.config, previous),
            onDismiss = { pending = null },
            onConfirm = {
                if (!canApplyRoutingImport(!state.saving, state.config, previous)) return@RoutingImportConfirmation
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
internal fun SectionCard(title: String, content: @Composable () -> Unit) {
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
private fun RoutingPreviewCard(
    config: RoutingConfig,
    checker: DesktopRoutingChecker,
    ruleSetRevision: Int,
) {
    val languageTag = LocalDesktopLanguageTag.current
    val processRules = config.enabledGroups.any {
        it.sources.processNames.isNotEmpty() || it.sources.processPaths.isNotEmpty()
    }
    RoutingRulePreviewCard(
        config = config,
        preview = { current, value ->
            runCatching { desktopRoutingPreviewMessage(current, value, checker, languageTag) }
                .getOrElse { it.message ?: routingEditorText("preview_error", languageTag) }
        },
        previewKey = checker to ruleSetRevision,
        labels = RoutingRulePreviewLabels(
            title = routingEditorText(if (processRules) "preview_desktop_title" else "preview_title", languageTag),
            input = routingEditorText(if (processRules) "preview_desktop_input" else "preview_input", languageTag),
            inputTag = DesktopRoutingScreenTags.CHECK_INPUT,
            resultTag = DesktopRoutingScreenTags.CHECK_RESULT,
            languageTag = languageTag,
        ),
    )
}

private fun saveDraft(
    state: DesktopRoutingEditorState,
    draft: DesktopRoutingGroupDraft,
    creating: Boolean,
    language: String,
): RoutingDraftFeedback? {
    if (!creating && state.config.groups.firstOrNull { it.id == draft.original.id } != draft.original) {
        return RoutingDraftFeedback.Label("group_changed")
    }
    val group = runCatching { draft.toGroup(creating = creating, languageTag = language) }.getOrElse {
        return if (it is RoutingDraftFailure) {
            RoutingDraftFeedback.Label(it.key)
        } else {
            RoutingDraftFeedback.Message(routingFailureMessage(it, DesktopRoutingEditorState.INVALID_CHANGE))
        }
    }
    val saved = if (creating) state.insert(group) else state.update(group)
    if (saved) return null
    val error = state.error ?: DesktopRoutingEditorState.INVALID_CHANGE
    state.showMessage(null)
    return RoutingDraftFeedback.Message(error)
}

@Composable
private fun DesktopRoutingScreenFooter(
    state: DesktopRoutingEditorState,
    selectedMode: DesktopSplitTunnelMode,
    onModeChange: (DesktopSplitTunnelMode) -> Unit,
    dnsPresetId: String?,
    onOpenDns: (() -> Unit)?,
    regionLanguageTag: String,
    ruleSets: DesktopRuleSetStore,
    zone: ZoneId,
    onExport: (String) -> Unit,
    importError: String?,
    onImportError: (String?) -> Unit,
    onRuleSetRevision: () -> Unit,
    editor: RoutingPolicyDraftState,
) {
    DesktopSplitTunnelModeSelector(selectedMode, onModeChange)
    if (state.config.dnsProvider == ru.ozero.shared.routingui.DnsProvider.ENGINE &&
        dnsPresetId != null &&
        onOpenDns != null
    ) {
        ru.ozero.desktop.DesktopDnsSettingsEntry(dnsPresetId, onOpenDns)
    }
    RoutingRegionSection(state, regionLanguageTag)
    RoutingFooter(state, ruleSets, zone, onExport, importError, onImportError, onRuleSetRevision) {
        editor.cancel()
    }
}
