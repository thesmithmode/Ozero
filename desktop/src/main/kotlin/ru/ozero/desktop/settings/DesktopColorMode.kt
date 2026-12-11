package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ru.ozero.desktop.SettingsRadioRow
import ru.ozero.desktop.SettingsSectionHeader

enum class DesktopColorMode(val title: String, val description: String) {
    SYSTEM("Системная", "Следовать оформлению Windows или Linux."),
    LIGHT("Светлая", "Всегда использовать светлое оформление."),
    DARK("Тёмная", "Всегда использовать тёмное оформление."),
}

@Composable
internal fun DesktopColorModeSettingsScreen(
    selectedMode: DesktopColorMode,
    onModeSelected: (DesktopColorMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .selectableGroup(),
    ) {
        SettingsSectionHeader("Тема оформления")
        DesktopColorMode.entries.forEach { mode ->
            SettingsRadioRow(
                selected = selectedMode == mode,
                label = mode.title,
                hint = mode.description,
                onClick = { onModeSelected(mode) },
            )
        }
    }
}
