package ru.ozero.app.ui.settings.engines

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

@Composable
internal fun SingboxSubscriptionEditorDialog(
    name: String,
    url: String,
    labels: SingboxSubscriptionFieldLabels,
    title: String,
    confirmLabel: String,
    cancelLabel: String,
    error: String?,
    onNameChanged: (String) -> Unit,
    onUrlChanged: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmEnabled: Boolean = true,
    nameEnabled: Boolean = true,
    urlEnabled: Boolean = true,
    dismissEnabled: Boolean = true,
) {
    AlertDialog(
        modifier = LocalSingboxDialogPresentation.current.modifier,
        properties = LocalSingboxDialogPresentation.current.properties,
        onDismissRequest = { if (dismissEnabled) onDismiss() },
        title = { Text(title) },
        text = {
            SingboxSubscriptionFields(
                name = name,
                url = url,
                labels = labels,
                onNameChange = onNameChanged,
                onUrlChange = onUrlChanged,
                urlError = error,
                nameEnabled = nameEnabled,
                urlEnabled = urlEnabled,
                nameTag = "singbox_add_group_name",
                urlTag = "singbox_add_group_url",
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = confirmEnabled,
                modifier = Modifier.testTag("singbox_add_group_confirm"),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = dismissEnabled) { Text(cancelLabel) } },
    )
}
