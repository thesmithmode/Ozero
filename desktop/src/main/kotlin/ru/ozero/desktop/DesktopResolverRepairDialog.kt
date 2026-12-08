package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

@Composable
internal fun DesktopResolverRepairDialog(
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onRepair: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Системный DNS недоступен") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Ozero проверит службу systemd-resolved и при необходимости перезапустит её. " +
                        "Это может кратковременно прервать DNS для всех приложений. " +
                        "Подключение повторится после проверки DNS.",
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(onClick = onRepair, enabled = !busy) {
                Text(if (busy) "Проверка DNS…" else "Восстановить DNS и повторить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Отмена") }
        },
    )
}
