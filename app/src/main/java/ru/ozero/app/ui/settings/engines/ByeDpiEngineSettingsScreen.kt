package ru.ozero.app.ui.settings.engines

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R

@Composable
fun ByeDpiEngineSettingsScreen(
    onBack: () -> Unit,
    onOpenStrategyTest: () -> Unit = {},
    viewModel: ByeDpiEngineSettingsViewModel = hiltViewModel(),
) {
    BackHandler(onBack = onBack)
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val content = state as? ByeDpiSettingsUiState.Content
    val uiSettings = content?.uiSettings ?: ru.ozero.enginescore.settings.ByeDpiUiSettings.DEFAULT
    val labels = ByeDpiScreenLabels(
        modeTitle = stringResource(R.string.byedpi_mode_title),
        simple = stringResource(R.string.byedpi_mode_segment_ui),
        command = stringResource(R.string.byedpi_mode_segment_cmd),
        uiHint = stringResource(R.string.byedpi_mode_ui_hint),
        commandHint = stringResource(R.string.byedpi_mode_cmd_hint),
        argsDescription = stringResource(R.string.byedpi_args_description),
        save = stringResource(R.string.byedpi_save),
        reset = stringResource(R.string.byedpi_reset),
        strategy = stringResource(R.string.strategy_test_open),
        strategySummary = stringResource(R.string.strategy_test_summary),
    )
    val commandStatus = content?.let {
        if (it.usingDefault) {
            stringResource(R.string.byedpi_using_default_fmt, it.defaultArgs)
        } else {
            stringResource(R.string.byedpi_using_override)
        }
    }
    SharedByeDpiSettingsScreen(
        labels = labels,
        uiLabels = androidByeDpiUiLabels(uiSettings),
        useUiMode = content?.useUiMode ?: true,
        uiSettings = uiSettings,
        args = content?.args.orEmpty(),
        enabled = true,
        saveEnabled = content?.dirty == true,
        resetEnabled = content?.usingDefault == false,
        onModeChange = viewModel::onToggleUiMode,
        onUiChange = viewModel::onUiSettingsChange,
        onArgsChange = viewModel::onArgsChange,
        onSave = viewModel::onSave,
        onReset = viewModel::onResetToDefault,
        onBack = onBack,
        onStrategy = onOpenStrategyTest,
        commandStatus = commandStatus,
        loading = content == null,
        dns = content?.let {
            ByeDpiDnsState(
                text = it.dnsText,
                title = stringResource(R.string.byedpi_dns_label),
                description = stringResource(R.string.byedpi_dns_description),
                automatic = stringResource(R.string.byedpi_dns_auto),
                fieldLabel = stringResource(R.string.byedpi_dns_field_label),
                onPreset = viewModel::onDnsPreset, onChange = viewModel::onDnsChange,
            )
        },
    )
}
