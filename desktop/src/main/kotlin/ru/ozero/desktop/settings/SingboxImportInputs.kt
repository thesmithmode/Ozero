package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile

internal data class SingboxImportInputs(
    val profile: SingboxDesktopProfile?,
    val profileId: String?,
    val savedProfileId: String?,
    val importError: String?,
    val preferencesError: String?,
    val hasLocalProfile: Boolean = profile != null,
    val preferencesErrorEvent: Long = 0L,
    val manualFileImport: Pair<String, String>? = null,
    val onManualDialogChange: (Boolean) -> Unit = {},
    val discardManualFileImport: () -> Unit = {},
    val manualImportSuccess: Pair<String, String>? = null,
    val clearManualImportSuccess: () -> Unit = {},
    val clearManualFileImport: () -> Unit = {},
)

@Composable
internal fun rememberDesktopSingboxDialogs(importInputs: SingboxImportInputs): DesktopSingboxDialogsState {
    val dialogs = remember { DesktopSingboxDialogsState() }
    DisposableEffect(Unit) {
        onDispose { importInputs.onManualDialogChange(false) }
    }
    LaunchedEffect(importInputs.manualFileImport) {
        if (dialogs.manualDialog) {
            if (importInputs.manualFileImport != null) importInputs.discardManualFileImport()
            return@LaunchedEffect
        }
        importInputs.manualFileImport?.let { (name, text) ->
            dialogs.manualName = name
            dialogs.manualInput = text
            dialogs.manualDialog = true
            importInputs.onManualDialogChange(true)
            importInputs.clearManualFileImport()
        }
    }
    LaunchedEffect(importInputs.manualImportSuccess) {
        importInputs.manualImportSuccess?.let { (name, text) ->
            if (dialogs.manualDialog && dialogs.manualSavePending) {
                if (dialogs.manualName == name && dialogs.manualInput == text) {
                    dialogs.manualDialog = false
                    importInputs.onManualDialogChange(false)
                    dialogs.manualName = ""
                    dialogs.manualInput = ""
                }
            }
            dialogs.manualSavePending = false
            importInputs.clearManualImportSuccess()
        }
    }
    return dialogs
}
