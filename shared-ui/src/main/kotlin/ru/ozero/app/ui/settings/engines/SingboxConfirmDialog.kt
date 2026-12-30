package ru.ozero.app.ui.settings.engines

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Android's confirmation layout with platform-owned text, authorization and actions. */
@Composable
fun SingboxConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    cancelLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    AlertDialog(
        properties = LocalSingboxDialogPresentation.current.properties,
        onDismissRequest = onDismiss,
        modifier = modifier.then(LocalSingboxDialogPresentation.current.modifier),
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = confirmEnabled) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(cancelLabel) } },
    )
}
