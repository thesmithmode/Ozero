package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal fun SingboxAddGroupDialog(state: SingboxMainState, labels: SingboxMainLabels, actions: SingboxMainActions) {
    if (state.showAddGroup) {
        SingboxSubscriptionEditorDialog(
            name = state.addGroupName, url = state.addGroupUrl,
            labels = SingboxSubscriptionFieldLabels(labels.groupName, labels.groupUrl, labels.groupNamePlaceholder),
            title = labels.addGroupTitle, confirmLabel = labels.addGroupConfirm, cancelLabel = labels.cancel,
            error = state.addGroupError, onNameChanged = actions.addGroupName, onUrlChanged = actions.addGroupUrl,
            onConfirm = actions.confirmAddGroup, onDismiss = { actions.showAddGroup(false) },
            confirmEnabled = state.addGroupConfirmEnabled,
        )
    }
}

@Composable
internal fun SingboxManualLinksDialog(
    state: SingboxMainState, labels: SingboxMainLabels, actions: SingboxMainActions,
) {
    AlertDialog(
        modifier = LocalSingboxDialogPresentation.current.modifier,
        properties = LocalSingboxDialogPresentation.current.properties,
        onDismissRequest = { actions.showManualLinks(false) }, title = { Text(labels.addManual) },
        text = {
            Column {
                OutlinedTextField(
                    value = state.manualGroupName, enabled = !state.savingManual,
                    onValueChange = actions.manualGroupName, label = { Text(labels.manualName) },
                    placeholder = { Text(labels.groupNamePlaceholder) },
                    modifier = Modifier.fillMaxWidth().testTag("singbox_manual_name"), singleLine = true,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = state.manualInput, enabled = !state.savingManual,
                    onValueChange = actions.manualInput,
                    modifier = Modifier.fillMaxWidth().testTag("singbox_manual_input"),
                    placeholder = { Text("vless://, vmess://, trojan://, ss://") },
                    isError = state.manualError != null,
                    supportingText = if (state.manualError != null) {
                        { Text(state.manualError) }
                    } else {
                        null
                    },
                    singleLine = false, minLines = 3,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = actions.confirmManual, enabled = !state.savingManual,
                modifier = Modifier.testTag("singbox_manual_save"),
            ) { Text(labels.save) }
        },
        dismissButton = { TextButton(onClick = { actions.showManualLinks(false) }) { Text(labels.cancel) } },
    )
}
