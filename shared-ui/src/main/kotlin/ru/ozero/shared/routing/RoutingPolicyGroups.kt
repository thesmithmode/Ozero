package ru.ozero.shared.routing

import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupOps
import ru.ozero.shared.routingui.RoutingModelRules

data class RoutingPolicyGroupLabels(
    val heading: String,
    val add: String,
    val priority: (Int) -> String,
    val summary: (RoutingGroupListItem) -> String,
    val action: (RoutingGroupAction) -> String,
    val editorTitle: String = "Группа правил",
    val name: String = "Название группы",
    val actionTitle: String = "Действие",
    val edit: String = "Редактировать",
    val remove: String = "Удалить",
)

data class RoutingPolicyGroupOptions(
    val engines: List<String>,
    val directAllowed: Boolean,
    val languageTag: String,
    val labels: RoutingPolicyGroupLabels,
    val canEnable: (RoutingGroup) -> Boolean,
    val groupTag: (String) -> String,
    val switchTag: (String) -> String,
    val addTag: String,
    val emptyLabel: String? = null,
    val emptyColor: Color = Color.Unspecified,
    val editorTags: RoutingGroupEditorTags = RoutingGroupEditorTags(),
    val transports: Map<String, String> = emptyMap(),
    val errorText: (String) -> String = { it },
)

@Composable
fun RoutingPolicyGroups(
    config: RoutingConfig,
    enabled: Boolean,
    editor: RoutingPolicyDraftState,
    options: RoutingPolicyGroupOptions,
    nameFieldModifier: Modifier,
    showGroups: Boolean = true,
    onOpen: (RoutingGroup) -> Unit = {},
    onToggle: (RoutingGroup, Boolean) -> Unit,
    onMove: (RoutingGroup, Int) -> Unit,
    onRemove: (RoutingGroup) -> Boolean,
    onSave: (RoutingGroupDraft, Boolean) -> Unit,
    platformFields: @Composable (RoutingGroupDraft, (RoutingGroupDraft) -> Unit) -> Unit,
) {
    if (showGroups) {
        Text(options.labels.heading, style = MaterialTheme.typography.titleMedium)
        if (config.groups.isEmpty()) {
            options.emptyLabel?.let { Text(it, color = options.emptyColor) }
        }
        RoutingGroupList(config.groups) { item ->
            val group = item.group
            RoutingGroupRow(
                name = group.name,
                priority = options.labels.priority(item.index + 1),
                summary = options.labels.summary(item),
                enabled = group.enabled,
                canMoveUp = item.canMoveUp,
                canMoveDown = item.canMoveDown,
                editable = enabled,
                canEnable = options.canEnable(group),
                onToggle = { onToggle(group, it) },
                onMove = { onMove(group, it) },
                onEdit = {
                    onOpen(group)
                    editor.open(group)
                },
                onRemove = {
                    if (onRemove(group) && editor.draft?.original?.id == group.id) editor.cancel()
                },
                modifier = Modifier.testTag(options.groupTag(group.id)),
                switchModifier = Modifier.testTag(options.switchTag(group.id)),
                languageTag = options.languageTag,
                editLabel = options.labels.edit,
                removeLabel = options.labels.remove,
            )
        }
        Button(
            onClick = { editor.create(RoutingGroupOps.addGroup(config).second) },
            enabled = enabled && config.groups.size < RoutingModelRules.MAX_GROUPS,
            modifier = Modifier.testTag(options.addTag),
        ) { Text(options.labels.add) }
    }
    val draft = editor.draft
    if (enabled && draft != null) {
        RoutingGroupEditor(
            draft = draft,
            availableEngineIds = options.engines,
            directAllowed = options.directAllowed,
            onDraftChange = editor::change,
            onCancel = editor::cancel,
            onSave = { onSave(draft, editor.creating) },
            error = when (val issue = editor.feedback) {
                is RoutingDraftFeedback.Label -> routingEditorText(issue.key, options.languageTag)
                is RoutingDraftFeedback.Message -> options.errorText(issue.value)
                null -> null
            },
            tags = options.editorTags,
            nameFieldModifier = nameFieldModifier,
            title = options.labels.editorTitle,
            nameLabel = options.labels.name,
            actionLabel = options.labels.actionTitle,
            actionText = options.labels.action,
            transports = options.transports,
            languageTag = options.languageTag,
        ) { platformFields(draft, editor::change) }
    }
}
