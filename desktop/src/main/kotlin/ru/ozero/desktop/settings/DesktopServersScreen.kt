package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.verticalScroll
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.desktopSurfaceOutlinedButtonColors
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopRuntimeSupport

internal const val DESKTOP_GFVPN_SERVER_SELECTOR_TEST_TAG = "desktop-gfvpn-server-selector"
internal const val DESKTOP_GFVPN_SERVER_OPTION_TEST_TAG_PREFIX = "desktop-gfvpn-server-option-"

@Composable
internal fun DesktopServersScreen(
    modifier: Modifier = Modifier,
    selectedServerId: String?,
    savedServerId: String?,
    preferencesError: String?,
    onServerSelect: (String) -> Unit,
    onSaveSelection: () -> Unit,
    onClearSelection: () -> Unit,
) {
    val options = remember { desktopGfVpnServerOptions() }
    val runtimeAvailable = GfVpnDesktopRuntimeSupport.AVAILABLE
    val selected = options.firstOrNull { it.id == selectedServerId }
    var expanded by remember { mutableStateOf(false) }
    val selectionSaved = runtimeAvailable && selectedServerId != null && selectedServerId == savedServerId

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DesktopServersInfoCard()
        preferencesError?.let { DesktopServerMessageCard(it, isError = true) }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .testTag(DESKTOP_GFVPN_SERVER_SELECTOR_TEST_TAG)
                .clickable { expanded = true },
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
            border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("Сервер", style = MaterialTheme.typography.labelMedium, color = OzeroDesktopPalette.Text2)
                Text(
                    text = selected?.label ?: "Выберите сервер",
                    style = MaterialTheme.typography.bodyLarge,
                    color = OzeroDesktopPalette.Text,
                )
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.label) },
                        onClick = {
                            onServerSelect(option.id)
                            expanded = false
                        },
                        modifier = Modifier.testTag("$DESKTOP_GFVPN_SERVER_OPTION_TEST_TAG_PREFIX${option.id}"),
                    )
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
            border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Предпросмотр",
                    style = MaterialTheme.typography.labelMedium,
                    color = OzeroDesktopPalette.Text2,
                )
                Text(
                    text = selected?.label ?: "Сервер не выбран",
                    style = MaterialTheme.typography.bodyMedium,
                    color = OzeroDesktopPalette.Text,
                )
                Text(
                    text = when {
                        !runtimeAvailable ->
                            "Каталог доступен только для просмотра; desktop-подключение gfVPN недоступно."
                        selected == null -> "Выберите сервер из desktop-каталога."
                        selectionSaved -> "Выбор сохранён в настройках desktop."
                        else -> "Нажмите «Сохранить выбор», чтобы записать этот ID в настройки desktop."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text2,
                )
            }
        }

        Button(
            onClick = onSaveSelection,
            enabled = runtimeAvailable && selected != null && !selectionSaved,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
        ) {
            Text(if (selectionSaved) "Выбор сохранён" else "Сохранить выбор")
        }
        OutlinedButton(
            onClick = onClearSelection,
            enabled = selectedServerId != null || savedServerId != null,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = desktopSurfaceOutlinedButtonColors(),
            border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
        ) {
            Text("Очистить выбор")
        }
    }
}

@Composable
private fun DesktopServersInfoCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Каталог серверов gfVPN",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroDesktopPalette.Aqua,
            )
            Text(
                text = "Встроенный статичный список ID скопирован из Android-каталога. " +
                    "Он не обновляется и не проверяет доступность серверов.",
                style = MaterialTheme.typography.bodyMedium,
                color = OzeroDesktopPalette.Text2,
            )
            Text(
                text =
                "${GfVpnDesktopRuntimeSupport.USER_NOTICE} Парный маршрут Entry/Exit на desktop не поддерживается.",
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
    }
}

@Composable
private fun DesktopServerMessageCard(message: String, isError: Boolean) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) MaterialTheme.colorScheme.error else OzeroDesktopPalette.Text2,
        )
    }
}
