package ru.ozero.shared.routing

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import ru.ozero.shared.routingui.RoutingConfig

fun canApplyRoutingImport(enabled: Boolean, current: RoutingConfig?, previous: RoutingConfig?): Boolean =
    enabled && current == previous

@Composable
fun RoutingTransferDialog(
    title: String,
    message: String,
    confirmLabel: String,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm, enabled = enabled) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}
