package ru.ozero.shared.routing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Confirmation shared by routing editors before replacing an existing policy. */
@Composable
fun RoutingPresetDialog(
    title: String,
    description: String,
    confirm: String,
    cancel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    error: String? = null,
) {
    AlertDialog(
        modifier = Modifier.testTag("routing_preset_dialog"),
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(description)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("routing_preset_confirm")) {
                Text(confirm)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("routing_preset_cancel")) {
                Text(cancel)
            }
        },
    )
}

/** Preset choices share labels and availability supplied by the host platform. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoutingPresetButtons(
    russiaLabel: String,
    fullLabel: String,
    russiaEnabled: Boolean,
    fullEnabled: Boolean,
    onRussia: () -> Unit,
    onFull: () -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextButton(
            onClick = onRussia,
            enabled = russiaEnabled,
            modifier = Modifier.testTag("routing_preset_russia"),
        ) { Text(russiaLabel) }
        TextButton(
            onClick = onFull,
            enabled = fullEnabled,
            modifier = Modifier.testTag("routing_preset_full"),
        ) { Text(fullLabel) }
    }
}
