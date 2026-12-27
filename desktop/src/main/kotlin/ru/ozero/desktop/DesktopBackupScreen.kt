package ru.ozero.desktop

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ru.ozero.app.ui.backup.BackupPicker
import ru.ozero.app.ui.backup.SharedBackupScreen
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.desktopString

internal class DesktopBackupPreview(
    val available: Set<BackupCategory>,
    val confirm: (Set<BackupCategory>) -> Unit,
)

internal class DesktopBackupImport(
    val request: () -> Unit,
    val picker: BackupPicker<BackupCategory>?,
)

@Composable
private fun desktopBackupLabels() =
    BackupCategory.entries.associateWith { desktopString("desktop_backup_category_" + it.name.lowercase()) }

@Composable
internal fun rememberDesktopBackupImport(
    busy: Boolean,
    onImport: ((DesktopBackupPreview) -> Unit) -> Unit,
): DesktopBackupImport {
    var preview by remember { mutableStateOf<DesktopBackupPreview?>(null) }
    val picker = preview?.takeUnless { busy }?.let { pending ->
        BackupPicker(
            title = desktopString("backup_select_import_title"),
            labels = desktopBackupLabels(),
            available = pending.available,
            initiallySelected = pending.available.intersect(BackupCategory.standard),
            confirmLabel = desktopString("backup_confirm"),
            cancelLabel = desktopString("backup_cancel"),
            onConfirm = {
                preview = null
                pending.confirm(it)
            },
            onDismiss = { preview = null },
        )
    }
    return DesktopBackupImport(request = { onImport { preview = it } }, picker = picker)
}

@Composable
internal fun DesktopBackupScreen(
    modifier: Modifier = Modifier,
    message: String?,
    busy: Boolean,
    onExport: (Set<BackupCategory>) -> Unit,
    onImport: ((DesktopBackupPreview) -> Unit) -> Unit,
    onBack: () -> Unit = {},
    onMessageDismissed: (String) -> Unit = {},
) {
    var selected by remember { mutableStateOf(BackupCategory.standard) }
    val restore = rememberDesktopBackupImport(busy, onImport)
    val labels = desktopBackupLabels()
    SharedBackupScreen(
        title = desktopString("backup_title"),
        onBack = onBack,
        backDescription = desktopString("settings_back"),
        warning = desktopString("backup_warning"),
        exportLabel = desktopString("backup_export_button"),
        importLabel = desktopString("backup_import_button"),
        busy = busy,
        enabled = !busy && restore.picker == null && message == null,
        importOnly = false,
        snackbar = rememberBackupSnackbar(message, onMessageDismissed),
        exportPicker = BackupPicker(
            title = desktopString("backup_select_export_title"),
            labels = labels,
            available = labels.keys,
            initiallySelected = selected,
            confirmLabel = desktopString("backup_confirm"),
            cancelLabel = desktopString("backup_cancel"),
            onConfirm = {
                selected = it
                onExport(it)
            },
        ),
        onImport = restore.request,
        importPicker = restore.picker,
        modifier = modifier,
    )
}

@Composable
private fun rememberBackupSnackbar(message: String?, onDismiss: (String) -> Unit): SnackbarHostState {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message) {
        if (message != null) {
            snackbar.showSnackbar(message)
            onDismiss(message)
        }
    }
    return snackbar
}
