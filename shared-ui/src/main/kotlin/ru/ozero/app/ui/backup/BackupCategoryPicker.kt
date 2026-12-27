package ru.ozero.app.ui.backup

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal class BackupPicker<T : Enum<*>>(
    val title: String,
    val labels: Map<T, String>,
    val available: Set<T>,
    val initiallySelected: Set<T>,
    val confirmLabel: String,
    val cancelLabel: String,
    val onConfirm: (Set<T>) -> Unit,
    val onDismiss: () -> Unit = {},
    val confirmEnabled: Boolean = true,
    val replacementWarnings: Map<T, String> = emptyMap(),
)

@Composable
internal fun <T : Enum<*>> BackupCategoryPicker(picker: BackupPicker<T>, onClose: () -> Unit = {}) {
    // Save the draft, including an empty selection, never authorization to open a document.
    val draftSaver = Saver<Set<T>, String>(
        save = { selected -> selected.joinToString(",") { it.name } },
        restore = { encoded ->
            val names = encoded.split(',').toSet()
            picker.labels.keys.filterTo(linkedSetOf()) { it.name in names }
        },
    )
    var selected by rememberSaveable(stateSaver = draftSaver) { mutableStateOf(picker.initiallySelected) }
    val available = picker.available
    val onDismiss = {
        onClose()
        picker.onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(picker.title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                picker.replacementWarnings.forEach { (category, warning) ->
                    if (category in selected && category in available) {
                        Text(warning, style = MaterialTheme.typography.bodySmall)
                    }
                }
                picker.labels.forEach { (category, label) ->
                    val enabled = category in available
                    val checked = enabled && category in selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            enabled = enabled,
                            onCheckedChange = { isChecked ->
                                selected = if (isChecked) selected + category else selected - category
                            },
                            modifier = Modifier.testTag(BackupTestTags.CATEGORY_CHECKBOX_PREFIX + category.name),
                        )
                        Spacer(Modifier.padding(end = 8.dp))
                        Text(
                            text = label,
                            color = if (enabled) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onClose()
                    picker.onConfirm(selected.intersect(available))
                },
                enabled = picker.confirmEnabled && selected.intersect(available).isNotEmpty(),
                modifier = Modifier.testTag(BackupTestTags.CATEGORY_CONFIRM),
            ) {
                Text(picker.confirmLabel)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag(BackupTestTags.CATEGORY_CANCEL),
            ) {
                Text(picker.cancelLabel)
            }
        },
    )
}
