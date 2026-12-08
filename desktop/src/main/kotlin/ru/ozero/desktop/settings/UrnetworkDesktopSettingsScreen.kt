package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection

@Composable
internal fun UrnetworkDesktopSettingsScreen(
    termsAccepted: Boolean,
    connection: UrnetworkDesktopConnection.Snapshot,
    runtimeSupported: Boolean,
    onAcceptTerms: () -> Boolean,
    modifier: Modifier = Modifier,
) {
    var showTerms by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .testTag("urnetwork_desktop_settings"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("URnetwork", style = MaterialTheme.typography.titleMedium)
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Состояние встроенного компонента", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (runtimeSupported) {
                        "Встроенный runtime доступен на Windows и Linux x64."
                    } else {
                        "Встроенный runtime поддерживает только Windows и Linux x64; " +
                            "на этой системе он недоступен."
                    },
                )
                Text("Сеанс: ${connectionLabel(connection)}")
                if (connection.failure != null) {
                    Text(
                        "Ошибка. Подробности смотрите в журнале.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Условия сервиса", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (termsAccepted) {
                        "Условия подтверждены."
                    } else {
                        "Условия ещё не подтверждены."
                    },
                )
                if (!termsAccepted) {
                    Button(onClick = { showTerms = true }, modifier = Modifier.testTag("urnetwork_review_terms")) {
                        Text("Просмотреть и принять")
                    }
                }
                if (saveError) {
                    Text(
                        "Не удалось сохранить подтверждение условий.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Настройки сервиса", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Выбор региона, режима, фиксированного IP, " +
                        "анонимизации, проверка IP, баланс и статистика " +
                        "расшаренного трафика пока недоступны " +
                        "в версии для ПК.",
                )
                Text(
                    "Эти параметры не меняются из этого экрана. " +
                        "Подключение и отключение выполняются кнопкой " +
                        "питания на главном экране.",
                )
            }
        }
    }

    if (showTerms) {
        AlertDialog(
            onDismissRequest = { showTerms = false },
            title = { Text("Условия URnetwork") },
            text = {
                Text(
                    "URnetwork использует отдельную учётную запись " +
                        "и сетевой компонент. " +
                        "Продолжая, вы принимаете условия URnetwork.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        saveError = !onAcceptTerms()
                        if (!saveError) showTerms = false
                    },
                    modifier = Modifier.testTag("urnetwork_accept_terms"),
                ) {
                    Text("Принять")
                }
            },
            dismissButton = {
                TextButton(onClick = { showTerms = false }) { Text("Отмена") }
            },
        )
    }
}

private fun connectionLabel(snapshot: UrnetworkDesktopConnection.Snapshot): String = when (snapshot.state) {
    UrnetworkDesktopConnection.State.STOPPED -> "отключён"
    UrnetworkDesktopConnection.State.STARTING -> "подключение"
    UrnetworkDesktopConnection.State.CONNECTED ->
        "подключён, сквозной трафик не подтверждён"
    UrnetworkDesktopConnection.State.VERIFIED ->
        "подключён, сквозной трафик подтверждён"
    UrnetworkDesktopConnection.State.STOPPING -> "отключение"
    UrnetworkDesktopConnection.State.FAILED -> "ошибка"
}
