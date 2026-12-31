package ru.ozero.desktop

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ru.ozero.app.ui.strategy.SharedStrategySettingsSheet
import ru.ozero.app.ui.strategy.StrategySettingsLabels
import ru.ozero.desktop.settings.desktopString

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun DesktopStrategySettingsSheet(options: DesktopStrategyOptions, enabled: Boolean, dismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.testTag("strategy_settings_sheet"),
    ) {
        SharedStrategySettingsSheet(options.value, options::update, enabled, strategySettingsLabels())
    }
}

@Composable
private fun strategySettingsLabels(): StrategySettingsLabels = StrategySettingsLabels(
    title = desktopString("strategy_settings_title"),
    empty = desktopString("strategy_settings_field_empty"),
    requestsPerDomain = desktopString("strategy_settings_requests_per_domain"),
    concurrentLimit = desktopString("strategy_settings_concurrent_limit"),
    timeout = desktopString("strategy_settings_timeout"),
    delay = desktopString("strategy_settings_delay"),
    useCustom = desktopString("strategy_settings_use_custom"),
    customStrategies = desktopString("strategy_settings_custom_strategies"),
    save = desktopString("strategy_settings_save"),
)
