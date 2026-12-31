package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal fun DesktopBackupRecoveryRequiredScreen(
    busy: Boolean,
    onExit: (() -> Unit)? = LocalDesktopTray.current?.exit,
) {
    OzeroDesktopTheme {
        Surface(Modifier.fillMaxSize(), color = OzeroDesktopPalette.Bg0) {
            Column(
                modifier = Modifier.fillMaxSize().testTag("backup_recovery_required")
                    .verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("Требуется восстановление настроек", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Откат прерванного изменения настроек не завершён. " +
                        "Подключение, изменения и новый экспорт заблокированы. " +
                        "Закройте Ozero и запустите снова, чтобы восстановить предыдущие настройки.",
                )
                if (onExit != null) {
                    Button(onClick = onExit, enabled = !busy) { Text("Закрыть Ozero") }
                }
            }
        }
        LocalLinuxAuthPrompt.current?.let { request ->
            key(request) { LinuxAuthOverlay(request) }
        }
    }
}
