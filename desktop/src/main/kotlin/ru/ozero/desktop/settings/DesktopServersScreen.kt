package ru.ozero.desktop.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.OzeroDesktopPalette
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
    val selectionSaved = runtimeAvailable && selectedServerId != null && selectedServerId == savedServerId

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        DesktopServerDropdown(options, selected, onServerSelect)
        DesktopServerPreview(selected, selectionSaved)
        preferencesError?.let {
            Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        DesktopServerActions(
            canSave = runtimeAvailable && selected != null && !selectionSaved,
            canClear = selectedServerId != null || savedServerId != null,
            selectionSaved = selectionSaved,
            onSaveSelection = onSaveSelection,
            onClearSelection = onClearSelection,
        )
        DesktopServersInfoCard()
    }
}

@Composable
private fun DesktopServerDropdown(
    options: List<DesktopGfVpnServerOption>,
    selected: DesktopGfVpnServerOption?,
    onServerSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
            .testTag(DESKTOP_GFVPN_SERVER_SELECTOR_TEST_TAG),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text("Сервер", style = MaterialTheme.typography.labelMedium)
            Text(selected?.label ?: "Выберите сервер", style = MaterialTheme.typography.bodyLarge)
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
}

@Composable
private fun DesktopServerPreview(selected: DesktopGfVpnServerOption?, selectionSaved: Boolean) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text("Предпросмотр", style = MaterialTheme.typography.labelMedium)
            Text(selected?.label ?: "Сервер не выбран", style = MaterialTheme.typography.bodyMedium)
            Text(
                text = when {
                    !GfVpnDesktopRuntimeSupport.AVAILABLE ->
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
}

@Composable
private fun DesktopServerActions(
    canSave: Boolean,
    canClear: Boolean,
    selectionSaved: Boolean,
    onSaveSelection: () -> Unit,
    onClearSelection: () -> Unit,
) {
    BoxWithConstraints {
        val compact = maxWidth < 360.dp || LocalDensity.current.fontScale > 1f
        val content: @Composable (Modifier) -> Unit = { buttonModifier ->
            Button(onClick = onSaveSelection, enabled = canSave, modifier = buttonModifier) {
                Text(if (selectionSaved) "Выбор сохранён" else "Сохранить выбор")
            }
            OutlinedButton(onClick = onClearSelection, enabled = canClear, modifier = buttonModifier) {
                Text("Очистить выбор")
            }
        }
        if (compact) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                content(Modifier.fillMaxWidth())
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                content(Modifier)
            }
        }
    }
}

@Composable
private fun DesktopServersInfoCard() {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Каталог серверов gfVPN", style = MaterialTheme.typography.labelMedium)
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
