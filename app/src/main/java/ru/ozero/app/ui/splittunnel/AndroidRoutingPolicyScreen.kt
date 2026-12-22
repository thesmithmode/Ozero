package ru.ozero.app.ui.splittunnel

import android.os.Build
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.Switch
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
import ru.ozero.shared.routing.RoutingActionSelector
import ru.ozero.shared.routing.RoutingDnsProviderSelector
import ru.ozero.shared.routing.RoutingDraftFailure
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routing.RoutingGroupEditor
import ru.ozero.shared.routing.RoutingGroupList
import ru.ozero.shared.routing.RoutingGroupRow
import ru.ozero.shared.routing.RoutingListField
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupOps
import ru.ozero.shared.routingui.RoutingModelRules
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
) {
    var draft by remember { mutableStateOf<RoutingGroupDraft?>(null) }
    var creating by remember { mutableStateOf(false) }
    var draftError by remember { mutableStateOf<String?>(null) }
    var submitted by remember { mutableStateOf<RoutingConfig?>(null) }
    var preset by remember { mutableStateOf<String?>(null) }
    val editorRequester = remember { BringIntoViewRequester() }
    val config = state.config
    val enabled = editable && !state.saving && submitted == null

    AndroidRoutingEditorEffects(
        draftId = draft?.original?.id,
        enabled = enabled,
        requester = editorRequester,
        state = state,
        submitted = submitted,
        onFinished = { error ->
            submitted = null
            draftError = error
            if (error == null) draft = null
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
                    TextButton(onClick = { preset = "russia" }, enabled = enabled) {
                        Text("Россия")
                    }
                    TextButton(onClick = { preset = "full" }, enabled = enabled) {
                        Text("Весь трафик через VPN")
                    }
                }
                AndroidRoutingGroups(
                    config = config,
                    enabled = enabled,
                    onChange = onChange,
                    onEdit = { group ->
                        creating = false
                        draft = RoutingGroupDraft(group)
                        draftError = null
                    },
                    onRemove = { group ->
                        if (draft?.original?.id == group.id) {
                            draft = null
                        }
                        onChange(RoutingGroupOps.remove(config, group.id))
                    },
                )
                Button(
                    onClick = {
                        creating = true
                        draft = RoutingGroupDraft(RoutingGroupOps.addGroup(config).second)
                        draftError = null
                    },
                    enabled = enabled && config.groups.size < RoutingModelRules.MAX_GROUPS,
                    modifier = Modifier.testTag("android_routing_add"),
                ) { Text("Добавить группу") }

                if (enabled && draft != null) {
                    val current = checkNotNull(draft)
                    AndroidRoutingEditor(
                        current = current,
                        apps = apps,
                        requester = editorRequester,
                        onDraftChange = {
                            draft = it
                            draftError = null
                        },
                        error = draftError,
                        onCancel = {
                            draft = null
                            draftError = null
                        },
                        onSave = {
                            saveAndroidDraft(config, current, creating, enabled) { next, error ->
                                draftError = error
                                if (next == config) {
                                    draft = null
                                } else if (next != null) {
                                    submitted = next
                                    onChange(next)
                                }
                            }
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
                                draft = null
                                draftError = null
                            } else {
                                submitted = next
                                onChange(next)
                            }
                        }
                    },
                )
            }
        }
    }
    preset?.let { selected ->
        AndroidPresetDialog(
            selected = selected,
            onDismiss = { preset = null },
            onConfirm = {
                if (config != null && enabled) {
                    val next = if (selected == "russia") androidRussiaPreset() else RoutingPresets.fullTunnel()
                    onChange(next.copy(dnsProvider = config.dnsProvider))
                    draft = null
                }
                preset = null
            },
        )
    }
}

@Composable
private fun AndroidRoutingEditorEffects(
    draftId: String?,
    enabled: Boolean,
    requester: BringIntoViewRequester,
    state: AndroidRoutingPolicyState,
    submitted: RoutingConfig?,
    onFinished: (String?) -> Unit,
) {
    LaunchedEffect(draftId, enabled) {
        if (draftId != null && enabled) {
            withFrameNanos { }
            withFrameNanos { }
            requester.bringIntoView()
        }
    }
    LaunchedEffect(state.config, state.saving, state.error) {
        if (submitted != null && state.config == submitted) {
            onFinished(null)
        } else if (submitted != null && !state.saving && state.error != null) {
            onFinished(state.error)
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
        RoutingGroupRow(
            name = group.name,
            priority = "Приоритет ${item.index + 1}",
            summary = if (item.showDetails) androidGroupSummary(group) else "",
            enabled = group.enabled,
            canMoveUp = item.canMoveUp,
            canMoveDown = item.canMoveDown,
            editable = enabled,
            canEnable = !group.sources.isEmpty(),
            onToggle = { onChange(RoutingGroupOps.setEnabled(config, group.id, it)) },
            onMove = { onChange(RoutingGroupOps.move(config, group.id, it)) },
            onEdit = { onEdit(group) },
            onRemove = { onRemove(group) },
            modifier = Modifier.testTag("android_routing_group_${group.id}"),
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
    RoutingActionSelector(
        selected = config.finalAction,
        engines = emptyList(),
        directAllowed = true,
        label = ::androidActionLabel,
        enabled = enabled,
    ) { onChange(config.copy(finalAction = it)) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Прямой доступ к локальным сетям", Modifier.weight(1f))
        Switch(
            checked = config.privateDirect,
            onCheckedChange = { onChange(config.copy(privateDirect = it)) },
            enabled = enabled,
        )
    }
    RoutingDnsProviderSelector(config.dnsProvider, { onChange(config.copy(dnsProvider = it)) }, enabled)
}

private fun androidDraftUpdate(config: RoutingConfig, draft: RoutingGroupDraft, creating: Boolean): RoutingConfig {
    val group = draft.toGroup().also { validateAndroidGroup(it, Build.VERSION.SDK_INT) }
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
    val sources = group.sources
    val count = sources.ruleSets.size + sources.remoteRuleSets.size + sources.domains.size +
        sources.domainSuffixes.size + sources.domainKeywords.size + sources.domainRegexes.size +
        sources.ipCidrs.size + sources.ports.size + sources.portRanges.size + sources.processNames.size +
        sources.networks.size + sources.protocols.size
    return "${androidActionLabel(group.action)} · Условий: $count"
}

private fun androidRussiaPreset(): RoutingConfig {
    val preset = RoutingPresets.russia()
    return preset.copy(groups = preset.groups.map { group ->
        group.copy(sources = group.sources.copy(processNames = emptyList()))
    })
}

@Composable
private fun AndroidPackageFields(
    draft: RoutingGroupDraft,
    apps: List<InstalledApp>,
    onChange: (RoutingGroupDraft) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        RoutingListField("Имена пакетов Android", draft.processNames) { onChange(draft.copy(processNames = it)) }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Поиск приложения") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        val needle = query.trim()
        apps.asSequence().filter {
            it.label.contains(needle, ignoreCase = true) || it.packageName.contains(needle, ignoreCase = true)
        }.take(30).forEach { app ->
            val selected = app.packageName in draft.selectedProcesses
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = selected,
                    onCheckedChange = {
                        val names = if (it) {
                            draft.selectedProcesses + app.packageName
                        } else {
                            draft.selectedProcesses - app.packageName
                        }
                        onChange(draft.copy(processNames = names.joinToString("\n")))
                    },
                )
                Text("${app.label} · ${app.packageName}", style = MaterialTheme.typography.bodySmall)
            }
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
