package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.ui.semantics.Role
import ru.ozero.desktop.settings.BackupCategory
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
    onImport: () -> Unit,
) {
    var selected by remember { mutableStateOf(BackupCategory.entries.toSet()) }
    var chooseCategories by remember { mutableStateOf(false) }
    var confirmImport by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Резервная копия настроек ПК", style = MaterialTheme.typography.titleMedium)
        Text(
            "В полную копию входят настройки приложения, профили WARP, sing-box и MASQUE, токен FPTN, " +
                "настройки MasterDNS и ByeDPI, а также группы подписок с URL, профилями и учётными данными. " +
                "Журналы и история сеансов не включаются. Файл целиком, включая токен FPTN и учётные данные, " +
                "шифруется паролем. Восстановить пароль нельзя, " +
                "поэтому храните его отдельно от файла. Импорт заменяет только те категории, " +
                "которые включены в файл.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally).testTag("desktop-backup-progress"),
            )
        }
        OutlinedButton(
            onClick = { chooseCategories = true },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("backup-categories"),
        ) {
            Text("Что включить в экспорт (${selected.size} из ${BackupCategory.entries.size})")
        }
        Button(onClick = { onExport(selected) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (busy) "Обработка резервной копии…" else "Экспортировать настройки в зашифрованную копию")
        }
        OutlinedButton(onClick = { confirmImport = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text("Импортировать настройки из зашифрованной копии")
        }
        message?.let { InfoCard(it) }
    }
    if (chooseCategories) {
        var draft by remember { mutableStateOf(selected) }
        AlertDialog(
            onDismissRequest = { chooseCategories = false },
            title = { Text("Что включить в экспорт") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    BackupCategory.entries.forEach { category ->
                        val checked = category in draft
                        Row(
                            modifier = Modifier.fillMaxWidth().testTag("backup-${category.name}")
                                .toggleable(checked, role = Role.Checkbox) {
                                    draft = if (it) draft + category else draft - category
                                }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked, onCheckedChange = null)
                            Text(category.label, Modifier.padding(start = 12.dp))
                        }
                    }
                    Text("При импорте изменятся только отмеченные категории. Частичная копия требует новой версии ПК.")
                }
            },
            confirmButton = {
                TextButton(enabled = draft.isNotEmpty(), onClick = {
                    selected = draft
                    chooseCategories = false
                }) { Text("Применить") }
            },
            dismissButton = {
                TextButton(onClick = { chooseCategories = false }) { Text("Отмена") }
            },
        )
    }
    if (confirmImport) {
        AlertDialog(
            onDismissRequest = { confirmImport = false },
            title = { Text("Заменить текущие настройки?") },
            text = {
                Text(
                    "Импорт заменит данные категорий из файла. " +
                        "Полная копия заменит все настройки, профили и подписки.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmImport = false
                    onImport()
                }) { Text("Продолжить импорт") }
            },
            dismissButton = {
                TextButton(onClick = { confirmImport = false }) { Text("Отмена") }
            },
        )
    }
}
