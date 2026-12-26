package ru.ozero.desktop.settings

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal fun GfVpnCyberportalConsentDialog(
    russian: Boolean,
    loading: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    onQuickStart: (() -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (russian) "Источник Cyberportal" else "Cyberportal source") },
        text = {
            Column(
                Modifier.heightIn(max = 180.dp)
                    .verticalScroll(rememberScrollState())
                    .testTag("gfvpn-cyberportal-consent-body"),
            ) {
                Text(
                    if (russian) {
                        "При загрузке каталога Cyberportal увидит ваш IP. Все сохранённые подписки и данные " +
                            "с настроенного сервера обновятся при добавлении пакета. Эти источники тоже " +
                            "увидят ваш IP. Выбранные серверы могут видеть трафик. Продолжайте, только " +
                            "если доверяете им."
                    } else {
                        "Cyberportal sees your IP when its catalogue is loaded. All saved subscriptions and " +
                            "data from the configured server are also refreshed when you add a pack. Those " +
                            "sources will see your IP too. Selected servers may see your traffic. Continue " +
                            "only if you trust them."
                    } + if (onQuickStart != null) {
                        if (russian) {
                            " При выборе «Загрузить и подключить» приложение случайно выберет до трёх пакетов, " +
                                "сохранит и обновит их подписки, подключит VPN и будет автоматически повторять " +
                                "обновления. Выбранные серверы могут видеть трафик."
                        } else {
                            " Load and connect randomly selects up to three packs, saves and refreshes their " +
                                "subscriptions, connects the VPN and automatically repeats updates. " +
                                "Selected servers may see traffic."
                        }
                    } else {
                        ""
                    },
                )
                if (loading) {
                    Text(if (russian) "Загрузка каталога…" else "Loading catalogue…")
                }
            }
        },
        confirmButton = {
            Column {
                if (onQuickStart != null) {
                    TextButton(
                        enabled = !loading,
                        onClick = onQuickStart,
                        modifier = Modifier.testTag("gfvpn-cyberportal-consent-quick-start"),
                    ) { Text(if (russian) "Загрузить и подключить" else "Load and connect") }
                }
                TextButton(
                    enabled = !loading,
                    onClick = onConfirm,
                    modifier = Modifier.testTag("gfvpn-cyberportal-consent-confirm"),
                ) { Text(if (russian) "Загрузить каталог" else "Load catalogue") }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("gfvpn-cyberportal-consent-cancel"),
            ) { Text(if (russian) "Отмена" else "Cancel") }
        },
    )
}

