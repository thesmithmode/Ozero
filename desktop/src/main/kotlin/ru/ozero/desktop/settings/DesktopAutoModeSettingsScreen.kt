package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ru.ozero.app.ui.settings.SharedAutoModeScreen

@Composable
fun DesktopAutoModeSettingsScreen(
    priority: List<String>,
    manualEngineId: String?,
    onMove: (engineId: String, delta: Int) -> Unit,
    modifier: Modifier = Modifier,
    saveError: String? = null,
    onBack: () -> Unit = {},
) {
    SharedAutoModeScreen(
        title = desktopString("auto_mode_screen_title"),
        backDescription = desktopString("settings_back"),
        onBack = onBack,
        priority = priority.filter { it in DESKTOP_SELECTABLE_ENGINE_IDS }.map { DesktopEngineOption.valueOf(it) },
        onMove = { engine, delta -> onMove(engine.name, delta) },
        warning = if (manualEngineId != null) desktopString("auto_mode_inactive_warning") else null,
        summary = desktopString("settings_auto_priority_summary"),
        up = desktopString("settings_auto_priority_move_up"),
        down = desktopString("settings_auto_priority_move_down"),
        modifier = modifier,
        saveError = saveError,
    )
}
