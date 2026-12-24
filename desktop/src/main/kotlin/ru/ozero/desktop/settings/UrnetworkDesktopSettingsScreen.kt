package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.LocalDesktopSessionStatus
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopPerformanceSettings
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopWindow

@Composable
internal fun UrnetworkDesktopSettingsScreen(
    termsAccepted: Boolean,
    connection: UrnetworkDesktopConnection.Snapshot,
    runtimeSupported: Boolean,
    onAcceptTerms: () -> Boolean,
    modifier: Modifier = Modifier,
    performance: UrnetworkDesktopPerformanceSettings? = null,
    performanceEditable: Boolean = runtimeSupported,
    onPerformanceChange: (UrnetworkDesktopPerformanceSettings) -> Boolean = { false },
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
        UrnetworkSettingsCard(desktopString("urnetwork_mode_title")) {
            UrnetworkPerformanceControls(
                performance = performance ?: UrnetworkDesktopPerformanceSettings(),
                enabled = performanceEditable && runtimeSupported,
                onChange = onPerformanceChange,
            )
            Text(
                if (connection.state == UrnetworkDesktopConnection.State.STOPPED) {
                    "Настройки применяются перед следующим подключением."
                } else {
                    "Изменения вступят в силу после переподключения."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        UrnetworkSettingsCard("Настройки сервиса") {
            Text(
                "Выбор региона, проверка IP, баланс и статистика расшаренного трафика " +
                    "пока недоступны в версии для ПК.",
            )
        }
    }

    if (showTerms) {
        UrnetworkTermsDialog(onAcceptTerms, onDismiss = { showTerms = false })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UrnetworkPerformanceControls(
    performance: UrnetworkDesktopPerformanceSettings,
    enabled: Boolean,
    onChange: (UrnetworkDesktopPerformanceSettings) -> Boolean,
) {
    var saveError by remember { mutableStateOf(false) }
    var confirmDirect by remember { mutableStateOf(false) }
    val save: (UrnetworkDesktopPerformanceSettings) -> Unit = { saveError = !onChange(it) }
    val modes = listOf(
        UrnetworkDesktopWindow.AUTO to "urnetwork_mode_auto",
        UrnetworkDesktopWindow.QUALITY to "urnetwork_mode_quality",
        UrnetworkDesktopWindow.SPEED to "urnetwork_mode_speed",
    )
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        modes.forEachIndexed { index, (mode, label) ->
            SegmentedButton(
                selected = performance.window == mode,
                onClick = { save(performance.withWindow(mode)) },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                modifier = Modifier.testTag("urnetwork-mode-" + mode.name.lowercase(java.util.Locale.ROOT)),
            ) { Text(desktopString(label)) }
        }
    }
    Text(desktopString("urnetwork_mode_hint"), style = MaterialTheme.typography.bodySmall)
    UrnetworkPerformanceToggle(
        label = desktopString("urnetwork_fixed_ip_size"),
        tag = "urnetwork_toggle_fixed_ip",
        checked = performance.fixedIpSize,
        enabled = enabled,
        onChange = { save(performance.withFixedIp(it)) },
    )
    Text(
        "Один peer вместо пула. При включении в режиме «Авто» будет выбран режим «Веб».",
        style = MaterialTheme.typography.bodySmall,
    )
    UrnetworkPerformanceToggle(
        label = desktopString("urnetwork_enhanced_anonymization"),
        tag = "urnetwork_toggle_enhanced_anonymization",
        checked = !performance.allowDirect,
        enabled = enabled,
        onChange = { anonymous ->
            if (anonymous) save(performance.copy(allowDirect = false)) else confirmDirect = true
        },
    )
    if (saveError) Text("Не удалось сохранить настройки режима.", color = MaterialTheme.colorScheme.error)
    if (confirmDirect) {
        AlertDialog(
            onDismissRequest = { confirmDirect = false },
            title = { Text("Разрешить прямой IP?") },
            text = { Text("При отключении усиленной анонимизации провайдер URnetwork может увидеть ваш исходный IP.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDirect = false
                    if (enabled) save(performance.copy(allowDirect = true))
                }, enabled = enabled, modifier = Modifier.testTag("urnetwork_allow_direct_confirm")) {
                    Text("Разрешить")
                }
            },
            dismissButton = { TextButton(onClick = { confirmDirect = false }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun UrnetworkPerformanceToggle(
    label: String,
    tag: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, onChange, modifier = Modifier.testTag(tag), enabled = enabled)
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
