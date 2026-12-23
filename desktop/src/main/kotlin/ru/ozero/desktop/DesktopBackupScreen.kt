package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.desktopString
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal fun DesktopBackupScreen(
    modifier: Modifier = Modifier,
    message: String?,
    busy: Boolean,
    onExport: (Set<BackupCategory>) -> Unit,
    onImport: (Set<BackupCategory>) -> Unit,
) {
    var selected by remember { mutableStateOf(BackupCategory.standard) }
    var chooseCategories by remember { mutableStateOf(false) }
    var confirmImport by remember { mutableStateOf(false) }
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally).testTag("desktop-backup-progress"),
            )
        }
        message?.let { status ->
            // Keep the result visible even when the user scrolled down to import or export.
            Box(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
                InfoCard(status)
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Резервная копия настроек ПК", style = MaterialTheme.typography.titleMedium)
            Text(
                "Файл содержит учётные данные и защищён паролем. Восстановить пароль нельзя: храните его отдельно.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = { onExport(selected) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(
                    if (busy) "Обработка резервной копии…" else desktopString("backup_export_button"),
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
            }
            OutlinedButton(onClick = { confirmImport = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(
                    desktopString("backup_import_button"),
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
            }
            TextButton(
                onClick = { chooseCategories = true },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("backup-categories"),
            ) {
                Text("Что включить в экспорт (${selected.size} из ${BackupCategory.entries.size})")
            }
            Text(
                "Журналы и история сеансов не сохраняются. " +
                    "Импорт заменяет только выбранные категории, которые есть в файле.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (chooseCategories) {
        var draft by remember { mutableStateOf(selected) }
        AlertDialog(
            onDismissRequest = { chooseCategories = false },
            title = { Text("Что включить в экспорт") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "Полная копия: настройки приложения, профили WARP, sing-box и MASQUE, " +
                            "токен FPTN, настройки ByeDPI, сохранённые правила маршрутизации " +
                            "и группы подписок с URL и профилями.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    BackupCategoryRows("backup", draft) { draft = it }
                    Text("В этот файл попадут только отмеченные категории. Выбор для импорта задаётся отдельно.")
                    Text("gfVPN v2 выключен по умолчанию: при выборе экспортируются приватные ссылки и API-ключ.")
                }
            },
            confirmButton = {
                TextButton(enabled = draft.isNotEmpty(), onClick = {
                    selected = draft
                    chooseCategories = false
                }) { Text("Применить") }
            },
            dismissButton = {
                TextButton(onClick = { chooseCategories = false }) { Text(desktopString("backup_cancel")) }
            },
        )
    }
    if (confirmImport) {
        var restore by remember { mutableStateOf(BackupCategory.standard) }
        AlertDialog(
            onDismissRequest = { confirmImport = false },
            title = { Text("Заменить текущие настройки?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Что восстановить из файла? Всё неотмеченное останется без изменений.")
                    if (BackupCategory.CORE in restore) {
                        Text("Основные настройки включают запуск Ozero при входе в систему.")
                    }
                    BackupCategoryRows("restore", restore) { restore = it }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && restore.isNotEmpty(), onClick = {
                    confirmImport = false
                    onImport(restore)
                }) { Text("Продолжить импорт") }
            },
            dismissButton = {
                TextButton(onClick = { confirmImport = false }) { Text(desktopString("backup_cancel")) }
            },
        )
    }
}

@Composable
private fun BackupCategoryRows(
    prefix: String,
    selected: Set<BackupCategory>,
    onChange: (Set<BackupCategory>) -> Unit,
) {
    BackupCategory.entries.forEach { category ->
        val checked = category in selected
        Row(
            modifier = Modifier.fillMaxWidth().testTag("$prefix-${category.name}")
                .toggleable(checked, role = Role.Checkbox) {
                    onChange(if (it) selected + category else selected - category)
                }.padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked, onCheckedChange = null)
            Text(category.label, Modifier.padding(start = 12.dp))
        }
    }
}
