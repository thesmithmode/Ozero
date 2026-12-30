package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.File
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile

private fun chooseSingboxExportFile(languageTag: String): File? {
    val chooser = JFileChooser().apply {
        dialogTitle = DesktopStrings.get("desktop_singbox_export_dialog_title", languageTag)
        fileFilter = FileNameExtensionFilter(
            DesktopStrings.get("desktop_singbox_export_filter", languageTag), "json",
        )
        selectedFile = File("sing-box-profile.json")
    }
    return if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}

@Composable
internal fun SingboxProfileSummary(
    profile: SingboxDesktopProfile,
    selectionSaved: Boolean,
    onSaveSelection: () -> Unit,
    chooseExportFile: (() -> File?)? = null,
    canSave: Boolean = true,
    isCurrent: (SingboxDesktopProfile) -> Boolean = { true },
) {
    // Consent and outcome apply to these exact profile bytes, not to the next server.
    var confirmExport by remember(profile.sourceJson) { mutableStateOf(false) }
    var exportError by remember(profile.sourceJson) { mutableStateOf(false) }
    var exportComplete by remember(profile.sourceJson) { mutableStateOf(false) }
    var menuExpanded by remember(profile.sourceJson) { mutableStateOf(false) }
    val languageTag = LocalDesktopLanguageTag.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SingboxSaveSelectionButton(selectionSaved, canSave, onSaveSelection)
            Box {
                val menuDescription = desktopString("desktop_profile_actions")
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.testTag("desktop-singbox-profile-actions")
                        .semantics { contentDescription = menuDescription },
                ) { Icon(Icons.Default.MoreVert, contentDescription = null) }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text(desktopString("desktop_singbox_export")) },
                        onClick = {
                            menuExpanded = false
                            confirmExport = true
                            exportError = false
                            exportComplete = false
                        },
                    )
                }
            }
            if (exportError) {
                ProfileMessageCard(
                    desktopString("desktop_singbox_export_error"),
                )
            }
            if (exportComplete) {
                ProfileMessageCard(desktopString("desktop_singbox_export_done"))
            }
        }
    }
    if (confirmExport) {
        SingboxExportDialog(
            profile = profile,
            languageTag = languageTag,
            chooseExportFile = chooseExportFile,
            isCurrent = isCurrent,
            onDismiss = { confirmExport = false },
            onResult = { error, complete ->
                exportError = error
                exportComplete = complete
            },
        )
    }
}

@Composable
private fun SingboxSaveSelectionButton(
    selectionSaved: Boolean,
    canSave: Boolean,
    onSaveSelection: () -> Unit,
) {
    Button(
        onClick = onSaveSelection,
        enabled = canSave && !selectionSaved,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = OzeroDesktopPalette.StateConnected,
            contentColor = OzeroDesktopPalette.Ink,
        ),
    ) {
        Text(
            if (selectionSaved) {
                desktopString("desktop_singbox_selection_saved")
            } else {
                desktopString("desktop_singbox_save_selected")
            },
        )
    }
}

@Composable
private fun SingboxExportDialog(
    profile: SingboxDesktopProfile,
    languageTag: String,
    chooseExportFile: (() -> File?)?,
    isCurrent: (SingboxDesktopProfile) -> Boolean,
    onDismiss: () -> Unit,
    onResult: (Boolean, Boolean) -> Unit,
) {
    AlertDialog(
        onDismissRequest = { onDismiss() },
        title = { Text(desktopString("desktop_singbox_export_title")) },
        text = {
            Text(
                desktopString("desktop_singbox_export_warning"),
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    (
                        chooseExportFile?.invoke() ?: if (chooseExportFile == null) {
                            chooseSingboxExportFile(languageTag)
                        } else {
                            null
                        }
                        )?.let { file ->
                        val selected = file.toPath()
                        val destination = if (selected.fileName.toString().endsWith(".json", ignoreCase = true)) {
                            selected
                        } else {
                            selected.resolveSibling(selected.fileName.toString() + ".json")
                        }
                        val result = runCatching {
                            check(isCurrent(profile))
                            DesktopSingboxProfileExport().write(destination, profile.sourceJson)
                        }
                        onResult(result.isFailure, result.isSuccess)
                    }
                },
            ) {
                Text(desktopString("desktop_singbox_choose_file"))
            }
        },
        dismissButton = {
            TextButton(onClick = { onDismiss() }) { Text(desktopString("singbox_cancel")) }
        },
    )
}
