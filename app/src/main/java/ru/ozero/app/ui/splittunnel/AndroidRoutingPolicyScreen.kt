package ru.ozero.app.ui.splittunnel

import android.os.Build
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.unit.dp
import ru.ozero.shared.routing.RoutingDraftFailure
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routing.RoutingGroupEditor
import ru.ozero.shared.routing.RoutingGroupList
import ru.ozero.shared.routing.RoutingGroupRow
import ru.ozero.shared.routing.RoutingListField
import ru.ozero.shared.routing.RoutingPolicyDefaults
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routing.routingGroupSourceSummary
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupOps
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingPresets

private class AndroidRoutingDraftState {
    var draft by mutableStateOf<RoutingGroupDraft?>(null)
    var creating by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var submitted by mutableStateOf<RoutingConfig?>(null)
    var submittedAfterAttempt by mutableStateOf(0L)
    var preset by mutableStateOf<String?>(null)
    var openRequest by mutableStateOf(0)
}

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
) {
    val editor = remember { AndroidRoutingDraftState() }
    val editorRequester = remember { BringIntoViewRequester() }
    val config = state.config
    val enabled = editable && !state.saving && editor.submitted == null

    AndroidRoutingEditorEffects(
        draftId = editor.draft?.original?.id,
        openRequest = editor.openRequest,
        enabled = enabled,
        requester = editorRequester,
        state = state,
        submitted = editor.submitted,
        submittedAfterAttempt = editor.submittedAfterAttempt,
        onFinished = { error ->
            editor.submitted = null
            editor.error = error
            if (error == null) editor.draft = null
        },
    )

    Scaffold(
        modifier = Modifier.testTag("android_routing_policy"),
        topBar = {
            TopAppBar(
                title = { Text("Маршрутизация и DNS") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
                },
            )
        },
    ) { padding ->
        AndroidRoutingPolicyBody(state, apps, editable, enabled, editor, editorRequester, onChange, onReset, padding)
    }
    editor.preset?.let { selected ->
        AndroidPresetDialog(
            selected = selected,
            onDismiss = { editor.preset = null },
            onConfirm = {
                if (config != null && enabled) {
                    val next = if (selected == "russia") androidRussiaPreset() else RoutingPresets.fullTunnel()
                    onChange(next.copy(dnsProvider = config.dnsProvider))
                    editor.draft = null
                }
                editor.preset = null
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun AndroidRoutingPolicyBody(
    state: AndroidRoutingPolicyState,
    apps: List<InstalledApp>,
    editable: Boolean,
    enabled: Boolean,
    editor: AndroidRoutingDraftState,
    editorRequester: BringIntoViewRequester,
    onChange: (RoutingConfig) -> Unit,
    onReset: () -> Unit,
    padding: PaddingValues,
) {
    val config = state.config
    Column(
        Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (!state.loaded) {
            Text("Загрузка правил…")
        } else if (config == null) {
            Button(onClick = onReset, enabled = editable && !state.saving) { Text("Сбросить сохранённые правила") }
        } else {
            AndroidRoutingDefaults(config, enabled, onChange)
            RoutingRulePreviewCard(config)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { editor.preset = "russia" }, enabled = enabled) {
                    Text("Россия")
                }
                TextButton(onClick = { editor.preset = "full" }, enabled = enabled) {
                    Text("Весь трафик через VPN")
                }
            }
            AndroidRoutingGroups(
                config = config,
                enabled = enabled,
                onChange = onChange,
                onEdit = { group ->
                    if (editor.creating || editor.draft?.original != group) {
                        editor.creating = false
                        editor.draft = RoutingGroupDraft(group)
                        editor.error = null
                    }
                    editor.openRequest++
                },
                onRemove = { group ->
                    if (editor.draft?.original?.id == group.id) {
                        editor.draft = null
                    }
                    onChange(RoutingGroupOps.remove(config, group.id))
                },
            )
            Button(
                onClick = {
                    editor.creating = true
                    editor.draft = RoutingGroupDraft(RoutingGroupOps.addGroup(config).second)
                    editor.error = null
                    editor.openRequest++
                },
                enabled = enabled && config.groups.size < RoutingModelRules.MAX_GROUPS,
                modifier = Modifier.testTag("android_routing_add"),
            ) { Text("Добавить группу") }

            val current = editor.draft
            if (enabled && current != null) {
                AndroidRoutingEditor(
                    current = current,
                    apps = apps,
                    requester = editorRequester,
                    onDraftChange = {
                        editor.draft = it
                        editor.error = null
                    },
                    error = editor.error,
                    onCancel = {
                        editor.draft = null
                        editor.error = null
                    },
                    onSave = {
                        submitAndroidDraft(editor, config, current, state.writeAttempt, onChange)
                    },
                )
            }
        }
        if (state.loaded) {
            AndroidRoutingPolicyTransfer(
                config = config,
                enabled = enabled,
                onImport = { next ->
                    if (enabled) {
                        if (next == config) {
                            editor.draft = null
                            editor.error = null
                        } else {
                            editor.submittedAfterAttempt = state.writeAttempt
                            editor.submitted = next
                            onChange(next)
                        }
                    }
                },
            )
        }
    }
}

private fun submitAndroidDraft(
    editor: AndroidRoutingDraftState,
    config: RoutingConfig,
    current: RoutingGroupDraft,
    writeAttempt: Long,
    onChange: (RoutingConfig) -> Unit,
) {
    saveAndroidDraft(config, current, editor.creating, true) { next, error ->
        editor.error = error
        if (next == config) {
            editor.draft = null
        } else if (next != null) {
            editor.submittedAfterAttempt = writeAttempt
            editor.submitted = next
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
    submitted: RoutingConfig?,
    submittedAfterAttempt: Long,
    onFinished: (String?) -> Unit,
) {
    LaunchedEffect(draftId, openRequest, enabled) {
        if (draftId != null && enabled) {
            withFrameNanos { }
            withFrameNanos { }
            requester.bringIntoView()
        }
    }
    LaunchedEffect(submitted, submittedAfterAttempt, state.config, state.saving, state.error, state.writeAttempt) {
        if (submitted != null) {
            if (state.config == submitted) {
                onFinished(null)
            } else if (state.writeAttempt > submittedAfterAttempt && !state.saving && state.error != null) {
                onFinished(state.error)
            }
        }
    }
}

private fun saveAndroidDraft(
    config: RoutingConfig,
    draft: RoutingGroupDraft,
    creating: Boolean,
    enabled: Boolean,
    result: (RoutingConfig?, String?) -> Unit,
) {
    if (!enabled) return
    val next = try {
        androidDraftUpdate(config, draft, creating)
    } catch (failure: RoutingDraftFailure) {
        result(null, failure.message)
        return
    } catch (_: IllegalArgumentException) {
        result(null, "Проверьте поля группы.")
        return
    }
    result(next, null)
}

@Composable
private fun AndroidPresetDialog(selected: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Заменить группы правил?") },
        text = {
            Text(
                if (selected == "russia") {
                    "Группы будут заменены. Трафик вне групп пойдёт напрямую. DNS сохранится."
                } else {
                    "Группы будут удалены. Трафик пойдёт через VPN. DNS сохранится."
                },
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Заменить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AndroidRoutingEditor(
    current: RoutingGroupDraft,
    apps: List<InstalledApp>,
    requester: BringIntoViewRequester,
    onDraftChange: (RoutingGroupDraft) -> Unit,
    error: String?,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    RoutingGroupEditor(
        draft = current,
        availableEngineIds = emptyList(),
        directAllowed = true,
        nameFieldModifier = Modifier.bringIntoViewRequester(requester),
        onDraftChange = onDraftChange,
        actionText = ::androidActionLabel,
        error = error,
        onCancel = onCancel,
        onSave = onSave,
    ) {
        AndroidPackageFields(current, apps, onDraftChange)
    }
}

@Composable
private fun AndroidRoutingGroups(
    config: RoutingConfig,
    enabled: Boolean,
    onChange: (RoutingConfig) -> Unit,
    onEdit: (RoutingGroup) -> Unit,
    onRemove: (RoutingGroup) -> Unit,
) {
    Text("Группы правил", style = MaterialTheme.typography.titleMedium)
    RoutingGroupList(config.groups) { item ->
        val group = item.group
        val supported = try {
            validateAndroidGroup(group, Build.VERSION.SDK_INT)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
        RoutingGroupRow(
            name = group.name,
            priority = "Приоритет ${item.index + 1}",
            summary = when {
                !supported ->
                    "Условия или движок недоступны на этом устройстве. " +
                        "Отредактируйте или удалите группу."
                item.showDetails -> androidGroupSummary(group)
                else -> ""
            },
            enabled = group.enabled,
            canMoveUp = item.canMoveUp,
            canMoveDown = item.canMoveDown,
            editable = enabled,
            canEnable = !group.sources.isEmpty() && supported,
            onToggle = { onChange(RoutingGroupOps.setEnabled(config, group.id, it)) },
            onMove = { onChange(RoutingGroupOps.move(config, group.id, it)) },
            onEdit = { onEdit(group) },
            onRemove = { onRemove(group) },
            modifier = Modifier.testTag("android_routing_group_${group.id}"),
            switchModifier = Modifier.testTag("android_routing_switch_${group.id}"),
        )
    }
}

@Composable
private fun AndroidRoutingDefaults(config: RoutingConfig, enabled: Boolean, onChange: (RoutingConfig) -> Unit) {
    Text(
        "Правила применяются в указанном порядке. Пользовательская политика работает с Sing-box. " +
            "Режим приложений выше фильтрует трафик до правил.",
        style = MaterialTheme.typography.bodySmall,
    )
    Text("Маршрут по умолчанию", style = MaterialTheme.typography.titleMedium)
    RoutingPolicyDefaults(
        config = config,
        engines = emptyList(),
        directAllowed = true,
        actionLabel = ::androidActionLabel,
        privateLabel = "Прямой доступ к локальным сетям",
        onFinalAction = { onChange(config.copy(finalAction = it)) },
        onDnsProvider = { onChange(config.copy(dnsProvider = it)) },
        onPrivateDirect = { onChange(config.copy(privateDirect = it)) },
        enabled = enabled,
    )
}

private fun androidDraftUpdate(config: RoutingConfig, draft: RoutingGroupDraft, creating: Boolean): RoutingConfig {
    val group = draft.toGroup(creating = creating).also { validateAndroidGroup(it, Build.VERSION.SDK_INT) }
    if (creating) return config.copy(groups = config.groups + group)
    if (config.groups.firstOrNull { it.id == draft.original.id } != draft.original) {
        throw RoutingDraftFailure("Группа была изменена. Откройте её заново.")
    }
    return RoutingGroupOps.update(config, group)
}

private fun androidActionLabel(action: ru.ozero.shared.routingui.RoutingGroupAction): String =
    when (action.kind) {
        RoutingGroupActionKind.AUTO -> "Текущий движок"
        RoutingGroupActionKind.ENGINE -> "Недоступный движок: ${action.engineId}"
        RoutingGroupActionKind.DIRECT -> "Напрямую"
        RoutingGroupActionKind.BLOCK -> "Блокировать"
    }

private fun androidGroupSummary(group: RoutingGroup): String {
    return "${androidActionLabel(group.action)} · ${routingGroupSourceSummary(group)}"
}

private fun androidRussiaPreset(): RoutingConfig {
    val preset = RoutingPresets.russia()
    return preset.copy(
        groups = preset.groups.map { group ->
            group.copy(sources = group.sources.copy(processNames = emptyList()))
        },
    )
}

@Composable
private fun AndroidPackageFields(
    draft: RoutingGroupDraft,
    apps: List<InstalledApp>,
    onChange: (RoutingGroupDraft) -> Unit,
) {
    var query by remember(draft.original.id) { mutableStateOf("") }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        RoutingListField("Имена пакетов Android", draft.processNames) { onChange(draft.copy(processNames = it)) }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Поиск приложения") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        val selected = draft.selectedProcesses
        if (selected.isNotEmpty()) {
            Text("Выбранные приложения", style = MaterialTheme.typography.titleSmall)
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
            Text("Ещё ${matches.size - 30} — уточните поиск", style = MaterialTheme.typography.bodySmall)
        } else if (matches.isEmpty() && needle.isNotEmpty()) {
            Text("Других приложений не найдено", style = MaterialTheme.typography.bodySmall)
        }
    } else {
        Text("Маршрутизация по приложениям требует Android 10 или новее.")
        if (draft.processNames.isNotBlank()) {
            TextButton(onClick = { onChange(draft.copy(processNames = "")) }) { Text("Удалить имена пакетов") }
        }
    }
    if (draft.processPaths.isNotBlank() || draft.userIds.isNotBlank()) {
        Text("Пути процессов и UID доступны только на настольной платформе.")
        TextButton(onClick = { onChange(draft.copy(processPaths = "", userIds = "")) }) {
            Text("Удалить настольные условия")
        }
    }
}
