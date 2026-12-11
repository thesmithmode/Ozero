package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
    onExport: () -> Unit,
    onImport: () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Резервная копия настроек ПК", style = MaterialTheme.typography.titleMedium)
        Text(
            "В копию входят настройки приложения, профили WARP, sing-box и MASQUE, токен FPTN, " +
                "настройки MasterDNS и ByeDPI, а также группы подписок с URL, профилями и учётными данными. " +
                "Журналы и история сеансов не включаются. Файл целиком, включая токен FPTN и учётные данные, " +
                "шифруется паролем. Восстановить пароль нельзя, " +
                "поэтому храните его отдельно от файла. Импорт заменяет сохранённые настройки, профили " +
                "и группы подписок данными из копии.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally).testTag("desktop-backup-progress"),
            )
        }
        Button(onClick = onExport, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (busy) "Обработка резервной копии…" else "Экспортировать настройки в зашифрованную копию")
        }
        OutlinedButton(onClick = onImport, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text("Импортировать настройки из зашифрованной копии")
        }
        message?.let { InfoCard(it) }
    }
}
