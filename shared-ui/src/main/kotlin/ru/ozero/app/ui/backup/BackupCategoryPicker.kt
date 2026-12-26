package ru.ozero.app.ui.backup

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

class BackupCategoryOption(
    val id: String,
    val label: String,
    val checked: Boolean,
    val enabled: Boolean,
    val checkboxTag: String? = null,
    val rowTag: String? = null,
)

@Composable
fun BackupCategoryPicker(
    title: String,
    options: List<BackupCategoryOption>,
    confirmLabel: String,
    cancelLabel: String,
    confirmEnabled: Boolean,
    onToggle: (String, Boolean) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmTag: String? = null,
    cancelTag: String? = null,
    before: @Composable () -> Unit = {},
    after: @Composable () -> Unit = {},
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                before()
                options.forEach { option ->
                    val rowTag = option.rowTag
                    val rowModifier = if (rowTag != null) {
                        Modifier.testTag(rowTag).toggleable(
                            value = option.checked,
                            enabled = option.enabled,
                            role = Role.Checkbox,
                            onValueChange = { onToggle(option.id, it) },
                        )
                    } else {
                        Modifier
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().then(rowModifier).padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = option.checked,
                            enabled = option.enabled,
                            onCheckedChange = if (rowTag == null) ({ onToggle(option.id, it) }) else null,
                            modifier = option.checkboxTag?.let { Modifier.testTag(it) } ?: Modifier,
                        )
                        Spacer(Modifier.padding(end = 8.dp))
                        Text(
                            text = option.label,
                            color = if (option.enabled) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
                after()
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = confirmEnabled,
                modifier = confirmTag?.let { Modifier.testTag(it) } ?: Modifier,
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = cancelTag?.let { Modifier.testTag(it) } ?: Modifier,
            ) { Text(cancelLabel) }
        },
    )
}
