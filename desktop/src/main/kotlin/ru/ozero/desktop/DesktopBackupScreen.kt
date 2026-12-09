package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Резервная копия настроек ПК", style = MaterialTheme.typography.titleMedium)
        InfoCard(
            "В копию входят настройки приложения, профили WARP, sing-box и MASQUE, токен FPTN, " +
                "настройки MasterDNS и ByeDPI, а также группы подписок с URL, профилями и учётными данными. " +
                "Журналы и история сеансов не включаются. Файл целиком, включая токен FPTN и учётные данные, " +
                "шифруется паролем. Восстановить пароль нельзя, " +
                "поэтому храните его отдельно от файла. Импорт заменяет сохранённые настройки, профили " +
                "и группы подписок данными из копии.",
        )
        OutlinedButton(onClick = onExport, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (busy) "Обработка резервной копии…" else "Экспортировать настройки в зашифрованную копию")
        }
        OutlinedButton(onClick = onImport, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text("Импортировать настройки из зашифрованной копии")
        }
        message?.let { InfoCard(it) }
    }
}
