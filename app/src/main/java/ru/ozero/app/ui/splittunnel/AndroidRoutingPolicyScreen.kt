package ru.ozero.app.ui.splittunnel

import android.os.Build
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import ru.ozero.app.R
import ru.ozero.shared.routing.RoutingDraftFailure
import ru.ozero.shared.routing.RoutingDraftFeedback
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routing.RoutingListField
import ru.ozero.shared.routing.RoutingPolicyDefaultLabels
import ru.ozero.shared.routing.RoutingPolicyDefaultOptions
import ru.ozero.shared.routing.RoutingPolicyDraftState
import ru.ozero.shared.routing.RoutingPolicyGroupActions
import ru.ozero.shared.routing.RoutingPolicyGroupLabels
import ru.ozero.shared.routing.RoutingPolicyGroupOptions
import ru.ozero.shared.routing.RoutingPolicyPresetLabels
import ru.ozero.shared.routing.RoutingPolicyPresetOptions
import ru.ozero.shared.routing.RoutingPolicyScreen
import ru.ozero.shared.routing.RoutingPolicyScreenSlots
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routing.RoutingRulePreviewLabels
import ru.ozero.shared.routing.routingEditorText
import ru.ozero.shared.routing.routingGroupSourceSummary
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupOps
import ru.ozero.shared.routingui.RoutingPresets

/** Android uses the same group editor, ordering controls and DNS selector as desktop. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun AndroidRoutingPolicyScreen(
    state: AndroidRoutingPolicyState,
    apps: List<InstalledApp>,
    editable: Boolean,
    onBack: () -> Unit,
    onChange: (RoutingConfig) -> Unit,
    onReset: () -> Unit,
    currentWriteAttempt: () -> Long = { state.writeAttempt },
) {
    val editor = remember { RoutingPolicyDraftState() }
    val editorRequester = remember { BringIntoViewRequester() }
    val enabled = editable &&
        !state.saving &&
        (editor.submitted == null || (state.lastWrite?.attempt ?: 0) > editor.submittedAfterAttempt)
    val languageTag = LocalConfiguration.current.locales[0].toLanguageTag()
    val text: (String) -> String = { routingEditorText(it, languageTag) }
    val actionLabel: (ru.ozero.shared.routingui.RoutingGroupAction) -> String = { androidActionLabel(it, languageTag) }

    AndroidRoutingEditorEffects(
        draftId = editor.draft?.original?.id,
        openRequest = editor.openRequest,
        enabled = enabled,
        requester = editorRequester,
        state = state,
        editor = editor,
    )

    Scaffold(
        modifier = Modifier.testTag("android_routing_policy"),
        topBar = { AndroidRoutingPolicyTopBar(text, onBack) },
    ) { padding ->
        val config = state.config
        val resources = LocalContext.current.resources
        val unsupportedGroup = stringResource(R.string.routing_groups_unsupported)
        RoutingPolicyScreen(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            config = config, enabled = enabled, editor = editor, visible = state.loaded,
            nameFieldModifier = Modifier.bringIntoViewRequester(editorRequester),
            defaults = androidRoutingDefaults(config, actionLabel, text, onChange),
            presets = androidRoutingPresets(config, editor, text, onChange),
            groups = RoutingPolicyGroupOptions(
                engines = emptyList(),
                directAllowed = true,
                languageTag = languageTag,
                labels = RoutingPolicyGroupLabels(
                    heading = stringResource(R.string.routing_groups_heading),
                    add = stringResource(R.string.routing_groups_add),
                    priority = { resources.getString(R.string.routing_groups_priority, it) },
                    summary = { item ->
                        val supported = androidGroupSupported(item.group)
                        when {
                            !supported -> unsupportedGroup
                            item.showDetails -> androidGroupSummary(item.group, languageTag)
                            else -> ""
                        }
                    },
                    action = actionLabel,
                    editorTitle = stringResource(R.string.routing_group_editor_title),
                    name = stringResource(R.string.routing_group_name),
                    actionTitle = stringResource(R.string.routing_group_action),
                    edit = stringResource(R.string.routing_group_edit),
                    remove = stringResource(R.string.domain_list_delete),
                ),
                canEnable = { group ->
                    !group.sources.isEmpty() &&
                        androidGroupSupported(group)
                },
                groupTag = { "android_routing_group_$it" },
                switchTag = { "android_routing_switch_$it" },
                addTag = "android_routing_add",
            ),
            actions = androidRoutingActions(config, editor, state.writeAttempt, languageTag, onChange),
            slots = androidRoutingSlots(
                state, apps, editable, enabled, editor, languageTag, text, onChange, onReset, currentWriteAttempt,
            ),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AndroidRoutingPolicyTopBar(text: (String) -> String, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(text("policy_title")) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.settings_back))
            }
        },
    )
}

private fun androidRoutingDefaults(
    config: RoutingConfig?,
    actionLabel: (ru.ozero.shared.routingui.RoutingGroupAction) -> String,
    text: (String) -> String,
    onChange: (RoutingConfig) -> Unit,
) = RoutingPolicyDefaultOptions(
    engines = emptyList(), directAllowed = true, actionLabel = actionLabel,
    labels = RoutingPolicyDefaultLabels(heading = text("policy_default"), privateLabel = text("policy_private")),
    onFinalAction = { config?.let { current -> onChange(current.copy(finalAction = it)) } },
    onDnsProvider = { config?.let { current -> onChange(current.copy(dnsProvider = it)) } },
    onPrivateDirect = { config?.let { current -> onChange(current.copy(privateDirect = it)) } },
)

@Composable
private fun androidRoutingPresets(
    config: RoutingConfig?, editor: RoutingPolicyDraftState, text: (String) -> String,
    onChange: (RoutingConfig) -> Unit,
) = RoutingPolicyPresetOptions(
    russiaEnabled = true, rejectChanged = false, dismissWhenDisabled = true,
    labels = RoutingPolicyPresetLabels(
        russia = text("policy_russia"), full = text("policy_full"), title = text("policy_preset_title"),
        russiaDetail = text("policy_preset_russia_detail"), fullDetail = text("policy_preset_full_detail"),
        confirm = text("policy_replace"), cancel = stringResource(R.string.domain_list_cancel), changed = "",
    ),
    onApply = { russia ->
        val next = if (russia) RoutingPresets.russiaForAndroid() else RoutingPresets.fullTunnel()
        onChange(next.copy(dnsProvider = requireNotNull(config).dnsProvider))
        editor.cancel()
        null
    },
)

private fun androidRoutingActions(
    config: RoutingConfig?, editor: RoutingPolicyDraftState, writeAttempt: Long, languageTag: String,
    onChange: (RoutingConfig) -> Unit,
) = RoutingPolicyGroupActions(
    onToggle = { group, value -> onChange(RoutingGroupOps.setEnabled(requireNotNull(config), group.id, value)) },
    onMove = { group, delta -> onChange(RoutingGroupOps.move(requireNotNull(config), group.id, delta)) },
    onRemove = { group ->
        val next = RoutingGroupOps.remove(requireNotNull(config), group.id)
        if (editor.draft?.original?.id == group.id) editor.submit(next, writeAttempt)
        onChange(next)
        false // Android writes asynchronously; only the confirmed configuration can close this draft.
    },
    onSave = { draft, _ ->
        submitAndroidDraft(editor, requireNotNull(config), draft, writeAttempt, languageTag, onChange)
    },
)

private fun androidRoutingSlots(
    state: AndroidRoutingPolicyState, apps: List<InstalledApp>, editable: Boolean, enabled: Boolean,
    editor: RoutingPolicyDraftState, languageTag: String, text: (String) -> String,
    onChange: (RoutingConfig) -> Unit, onReset: () -> Unit, currentWriteAttempt: () -> Long,
): RoutingPolicyScreenSlots {
    val config = state.config
    return RoutingPolicyScreenSlots(
        header = {
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (!state.loaded) {
                Text(text("policy_loading"))
            } else if (config == null) {
                Button(onClick = onReset, enabled = editable && !state.saving) {
                    Text(text("policy_reset"))
                }
            }
        },
        preview = {
            config?.let {
                RoutingRulePreviewCard(
                    it,
                    labels = RoutingRulePreviewLabels(
                        title = text("preview_title"),
                        input = text("preview_input"),
                        languageTag = languageTag,
                    ),
                )
            }
        },
        footer = {
            if (state.loaded) {
                AndroidRoutingPolicyTransfer(
                    config = config,
                    enabled = enabled,
                    languageTag = languageTag,
                    writes = AndroidRoutingImportWrites(state, editable, currentWriteAttempt),
                    onImport = { next ->
                        if (enabled) {
                            if (next == config) {
                                editor.cancel()
                            } else {
                                editor.submit(next, state.writeAttempt)
                                onChange(next)
                            }
                        }
                    },
                )
            }
        },
        platformFields = { draft, change -> AndroidPackageFields(draft, apps, languageTag, change) },
    )
}

private fun androidGroupSupported(group: RoutingGroup): Boolean = try {
    validateAndroidGroup(group, Build.VERSION.SDK_INT)
    true
} catch (_: IllegalArgumentException) {
    false
}

private fun submitAndroidDraft(
    editor: RoutingPolicyDraftState,
    config: RoutingConfig,
    current: RoutingGroupDraft,
    writeAttempt: Long,
    languageTag: String,
    onChange: (RoutingConfig) -> Unit,
) {
    saveAndroidDraft(config, current, editor.creating, languageTag) { next, error ->
        editor.fail(error)
        if (next == config) {
            editor.cancel()
        } else if (next != null) {
            editor.submit(next, writeAttempt)
            onChange(next)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AndroidRoutingEditorEffects(
    draftId: String?,
    openRequest: Int,
    enabled: Boolean,
    requester: BringIntoViewRequester,
    state: AndroidRoutingPolicyState,
    editor: RoutingPolicyDraftState,
) {
    LaunchedEffect(draftId, openRequest, enabled) {
        if (draftId != null && enabled) {
            withFrameNanos { }
            withFrameNanos { }
            requester.bringIntoView()
        }
    }
    LaunchedEffect(
        editor.submitted, editor.submittedAfterAttempt, state,
    ) {
        val writeError = state.lastWrite?.takeIf { it.attempt == state.writeAttempt }?.error
        editor.observe(state.config, state.saving, writeError ?: state.error, state.writeAttempt)
    }
}

private fun saveAndroidDraft(
    config: RoutingConfig,
    draft: RoutingGroupDraft,
    creating: Boolean,
    languageTag: String,
    result: (RoutingConfig?, RoutingDraftFeedback?) -> Unit,
) {
    val next = try {
        androidDraftUpdate(config, draft, creating, languageTag)
    } catch (failure: RoutingDraftFailure) {
        result(null, RoutingDraftFeedback.Label(failure.key))
        return
    } catch (_: IllegalArgumentException) {
        result(null, RoutingDraftFeedback.Label("group_invalid"))
        return
    }
    result(next, null)
}

private fun androidDraftUpdate(
    config: RoutingConfig,
    draft: RoutingGroupDraft,
    creating: Boolean,
    languageTag: String,
): RoutingConfig {
    val group = draft.toGroup(creating = creating, languageTag = languageTag)
    validateAndroidGroup(group, Build.VERSION.SDK_INT)
    if (creating) return config.copy(groups = config.groups + group)
    if (config.groups.firstOrNull { it.id == draft.original.id } != draft.original) {
        throw RoutingDraftFailure("group_changed", languageTag)
    }
    return RoutingGroupOps.update(config, group)
}

private fun androidActionLabel(action: ru.ozero.shared.routingui.RoutingGroupAction, languageTag: String): String =
    when (action.kind) {
        RoutingGroupActionKind.AUTO -> routingEditorText("policy_auto", languageTag)
        RoutingGroupActionKind.ENGINE -> routingEditorText("policy_unavailable", languageTag)
            .replace("{engine}", action.engineId.toString())
        RoutingGroupActionKind.DIRECT -> routingEditorText("policy_direct", languageTag)
        RoutingGroupActionKind.BLOCK -> routingEditorText("policy_block", languageTag)
    }

private fun androidGroupSummary(group: RoutingGroup, languageTag: String): String {
    val sources = routingGroupSourceSummary(group) { key ->
        if (key == "uids") "UID" else routingEditorText("source_$key", languageTag)
    }
    return "${androidActionLabel(group.action, languageTag)} · $sources"
}

@Composable
private fun AndroidPackageFields(
    draft: RoutingGroupDraft,
    apps: List<InstalledApp>,
    languageTag: String,
    onChange: (RoutingGroupDraft) -> Unit,
) {
    fun text(key: String) = routingEditorText(key, languageTag)
    var query by remember(draft.original.id) { mutableStateOf("") }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        RoutingListField(text("package_names"), draft.processNames) { onChange(draft.copy(processNames = it)) }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(text("app_search")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        val selected = draft.selectedProcesses
        if (selected.isNotEmpty()) {
            Text(text("app_selected"), style = MaterialTheme.typography.titleSmall)
        }
        selected.forEach { packageName ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = true,
                    onCheckedChange = {
                        onChange(draft.copy(processNames = (selected - packageName).joinToString("\n")))
                    },
                    modifier = Modifier.testTag("android_routing_package_$packageName"),
                )
                val label = apps.firstOrNull { it.packageName == packageName }?.label
                Text(label?.let { "$it · $packageName" } ?: packageName, style = MaterialTheme.typography.bodySmall)
            }
        }
        val needle = query.trim()
        val matches = apps.filter {
            it.packageName !in selected &&
                (it.label.contains(needle, ignoreCase = true) || it.packageName.contains(needle, ignoreCase = true))
        }
        matches.take(30).forEach { app ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = false,
                    onCheckedChange = {
                        onChange(draft.copy(processNames = (selected + app.packageName).joinToString("\n")))
                    },
                    modifier = Modifier.testTag("android_routing_package_${app.packageName}"),
                )
                Text("${app.label} · ${app.packageName}", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (matches.size > 30) {
            Text(
                text("catalog_more").replace("{count}", (matches.size - 30).toString()),
                style = MaterialTheme.typography.bodySmall,
            )
        } else if (matches.isEmpty() && needle.isNotEmpty()) {
            Text(text("app_none"), style = MaterialTheme.typography.bodySmall)
        }
    } else {
        Text(text("app_version"))
        if (draft.processNames.isNotBlank()) {
            TextButton(onClick = { onChange(draft.copy(processNames = "")) }) { Text(text("packages_remove")) }
        }
    }
    if (draft.processPaths.isNotBlank() || draft.userIds.isNotBlank()) {
        Text(text("desktop_only"))
        TextButton(onClick = { onChange(draft.copy(processPaths = "", userIds = "")) }) {
            Text(text("desktop_remove"))
        }
    }
}
