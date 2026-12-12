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
import androidx.compose.material3.ProvideTextStyle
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
import ru.ozero.desktop.LocalDesktopSessionStatus
import ru.ozero.desktop.OzeroDesktopPalette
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

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
            .testTag("urnetwork_desktop_settings"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        UrnetworkSettingsCard("Состояние встроенного компонента") {
            Text(
                if (runtimeSupported) {
                    "Встроенный runtime доступен на Windows и Linux x64."
                } else {
                    "Встроенный runtime поддерживает только Windows и Linux x64; " +
                        "на этой системе он недоступен."
                },
            )
            Text("Сеанс: ${connectionLabel(connection, LocalDesktopSessionStatus.current)}")
            if (connection.failure != null) {
                Text(
                    "Ошибка. Подробности смотрите в журнале.",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        UrnetworkSettingsCard("Условия сервиса") {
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
        }
        UrnetworkSettingsCard("Настройки сервиса") {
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

    if (showTerms) {
        UrnetworkTermsDialog(onAcceptTerms, onDismiss = { showTerms = false })
    }
}

@Composable
internal fun UrnetworkTermsDialog(onAcceptTerms: () -> Boolean, onDismiss: () -> Unit) {
    var saveError by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { onDismiss() },
        title = { Text("Условия URnetwork") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "URnetwork использует отдельную учётную запись " +
                        "и сетевой компонент. " +
                        "Продолжая, вы принимаете условия URnetwork.",
                )
                if (saveError) {
                    Text(
                        "Не удалось сохранить подтверждение условий.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    saveError = !onAcceptTerms()
                    if (!saveError) onDismiss()
                },
                modifier = Modifier.testTag("urnetwork_accept_terms"),
            ) {
                Text("Принять")
            }
        },
        dismissButton = {
            TextButton(onClick = { onDismiss() }) { Text("Отмена") }
        },
    )
}

@Composable
private fun UrnetworkSettingsCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = OzeroDesktopPalette.Bg1,
            contentColor = OzeroDesktopPalette.Text2,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = OzeroDesktopPalette.Text)
            ProvideTextStyle(MaterialTheme.typography.bodyMedium, content)
        }
    }
}

private fun connectionLabel(
    snapshot: UrnetworkDesktopConnection.Snapshot,
    sessionStatus: String?,
): String = when (snapshot.state) {
    UrnetworkDesktopConnection.State.STOPPED -> "отключён"
    UrnetworkDesktopConnection.State.STARTING -> "подключение"
    UrnetworkDesktopConnection.State.CONNECTED ->
        if (sessionStatus != null) "Проверка подключения…" else "подключён, сквозной трафик не подтверждён"
    UrnetworkDesktopConnection.State.VERIFIED ->
        sessionStatus ?: "подключён, сквозной трафик подтверждён"
    UrnetworkDesktopConnection.State.STOPPING -> "отключение"
    UrnetworkDesktopConnection.State.FAILED -> "ошибка"
}
