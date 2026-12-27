package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
    val russian = languageTag.startsWith("ru", ignoreCase = true)
    val chooser = JFileChooser().apply {
        dialogTitle = if (russian) "Экспорт профиля sing-box" else "Export sing-box profile"
        fileFilter = FileNameExtensionFilter(
            if (russian) "Профиль sing-box (*.json)" else "Sing-box profile (*.json)", "json",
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
                        desktopSingboxText("Выбор сохранён", "Selection saved")
                    } else {
                        desktopSingboxText("Сохранить выбранный профиль", "Save selected profile")
                    },
                )
            }
            Box {
                val menuDescription = desktopSingboxText("Действия профиля", "Profile actions")
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.testTag("desktop-singbox-profile-actions")
                        .semantics { contentDescription = menuDescription },
                ) { Text("⋮") }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text(desktopSingboxText("Экспортировать JSON-профиль", "Export JSON profile")) },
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
                    desktopSingboxText(
                        "Не удалось экспортировать профиль. Выберите доступное место и повторите попытку.",
                        "Could not export the profile. Choose an accessible location and try again.",
                    ),
                )
            }
            if (exportComplete) {
                ProfileMessageCard(desktopSingboxText("JSON-профиль экспортирован.", "JSON profile exported."))
            }
        }
    }
    if (confirmExport) {
        AlertDialog(
            onDismissRequest = { confirmExport = false },
            title = { Text(desktopSingboxText("Экспортировать профиль sing-box?", "Export sing-box profile?")) },
            text = {
                Text(
                    desktopSingboxText(
                        "JSON-файл содержит адреса серверов и данные аутентификации. Храните его в безопасном месте.",
                        "The JSON file contains server addresses and authentication data. Store it safely.",
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmExport = false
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
                            exportError = result.isFailure
                            exportComplete = result.isSuccess
                        }
                    },
                ) {
                    Text(desktopSingboxText("Выбрать файл", "Choose file"))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmExport = false }) { Text(desktopString("singbox_cancel")) }
            },
        )
    }
}
