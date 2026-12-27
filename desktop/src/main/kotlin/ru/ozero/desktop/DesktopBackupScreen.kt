package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import ru.ozero.app.ui.backup.BackupCategoryOption
import ru.ozero.app.ui.backup.BackupCategoryPicker
import ru.ozero.app.ui.backup.SharedBackupScreen
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.desktopString

@Composable
internal fun DesktopBackupScreen(
    modifier: Modifier = Modifier,
    message: String?,
    busy: Boolean,
    onExport: (Set<BackupCategory>) -> Unit,
    onImport: (Set<BackupCategory>) -> Unit,
    onBack: () -> Unit = {},
) {
    var selected by remember { mutableStateOf(BackupCategory.standard) }
    var chooseCategories by remember { mutableStateOf(false) }
    var confirmImport by remember { mutableStateOf(false) }
    SharedBackupScreen(
        title = desktopString("backup_title"),
        onBack = onBack,
        backDescription = desktopString("settings_back"),
        warning = desktopString("desktop_backup_password_warning"),
        exportLabel = desktopString("backup_export_button"),
        importLabel = desktopString("backup_import_button"),
        busy = busy,
        enabled = !busy,
        importOnly = false,
        onExport = { onExport(selected) },
        onImport = { confirmImport = true },
        modifier = modifier,
        progressModifier = Modifier.testTag("desktop-backup-progress"),
        scrollActions = true,
        status = {
            message?.let { status ->
                Box(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
                    InfoCard(status)
                }
            }
        },
        extraActions = {
            TextButton(
                onClick = { chooseCategories = true },
                modifier = Modifier.fillMaxWidth().testTag("backup-categories"),
            ) {
                Text(desktopString("desktop_backup_categories_count", selected.size, BackupCategory.entries.size))
            }
        },
    )
    if (chooseCategories) {
        var draft by remember { mutableStateOf(selected) }
        BackupCategoryPicker(
            title = desktopString("desktop_backup_categories_title"),
            options = BackupCategory.entries.map { category ->
                BackupCategoryOption(
                    id = category.name,
                    label = desktopString("desktop_backup_category_" + category.name.lowercase()),
                    checked = category in draft,
                    enabled = true,
                    rowTag = "backup-${category.name}",
                )
            },
            confirmLabel = desktopString("strategy_test_apply"),
            cancelLabel = desktopString("backup_cancel"),
            confirmEnabled = draft.isNotEmpty(),
            onToggle = { id, checked ->
                val category = BackupCategory.valueOf(id)
                draft = if (checked) draft + category else draft - category
            },
            onConfirm = {
                selected = draft
                chooseCategories = false
            },
            onDismiss = { chooseCategories = false },
            before = { Text(desktopString("desktop_backup_full_scope"), style = MaterialTheme.typography.bodySmall) },
            after = {
                Text(desktopString("desktop_backup_selected_only"))
                Text(desktopString("desktop_backup_gfvpn_warning"))
            },
        )
    }
    if (confirmImport) {
        var restore by remember { mutableStateOf(BackupCategory.standard) }
        BackupCategoryPicker(
            title = desktopString("desktop_backup_replace_title"),
            options = BackupCategory.entries.map { category ->
                BackupCategoryOption(
                    id = category.name,
                    label = desktopString("desktop_backup_category_" + category.name.lowercase()),
                    checked = category in restore,
                    enabled = true,
                    rowTag = "restore-${category.name}",
                )
            },
            confirmLabel = desktopString("desktop_backup_continue_import"),
            cancelLabel = desktopString("backup_cancel"),
            confirmEnabled = !busy && restore.isNotEmpty(),
            onToggle = { id, checked ->
                val category = BackupCategory.valueOf(id)
                restore = if (checked) restore + category else restore - category
            },
            onConfirm = {
                confirmImport = false
                onImport(restore)
            },
            onDismiss = { confirmImport = false },
            before = {
                Text(desktopString("desktop_backup_restore_scope"))
                Text(desktopString("desktop_android_backup_import_note"))
                if (BackupCategory.CORE in restore) {
                    Text(desktopString("desktop_backup_autostart"))
                }
            },
        )
    }
}
