package ru.ozero.app.ui.settings.engines.singbox

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.SingboxAdvancedLabels
import ru.ozero.app.ui.settings.engines.SingboxAdvancedScreen
import ru.ozero.app.ui.settings.engines.SingboxAdvancedState
import ru.ozero.app.ui.settings.engines.SingboxMainMenuAction
import ru.ozero.enginewarp.DnsPresets

@Composable
fun SingboxAdvancedSettingsScreen(
    onBack: () -> Unit,
    viewModel: SingboxEngineSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val restoreError = state.restoreError
    LaunchedEffect(restoreError) {
        if (restoreError != null) {
            snackbar.showSnackbar(restoreError)
            viewModel.consumeRestoreError()
        }
    }
    SingboxAdvancedScreen(
        state = SingboxAdvancedState(
            sortByName = state.sortOrder == SortOrder.BY_NAME,
            dnsPresetId = state.dnsPresetId,
            dnsOptions = DnsPresets.ALL.map { it.id to it.name },
            timeoutSeconds = state.probeTimeoutSeconds,
            canEdit = true,
            canPing = state.groups.isNotEmpty() && state.isPinging.isEmpty(),
            canRefresh = state.groups.isNotEmpty() && state.isRefreshing.isEmpty(),
            restoring = state.isRestoringDefaults,
            menuActions = if (state.pinnedProfileId != null && state.pinnedProfile == null) {
                listOf(SingboxMainMenuAction("unpin", stringResource(R.string.saved_strategy_unpin)))
            } else {
                emptyList()
            },
        ),
        labels = SingboxAdvancedLabels(
            title = stringResource(R.string.singbox_advanced_title),
            sort = stringResource(R.string.singbox_sort_section),
            latency = stringResource(R.string.singbox_sort_by_latency),
            name = stringResource(R.string.singbox_sort_by_name),
            dns = stringResource(R.string.singbox_dns_section),
            dnsSummary = stringResource(R.string.singbox_dns_summary),
            timeout = stringResource(R.string.singbox_probe_timeout_label),
            timeoutValue = { stringResource(R.string.singbox_probe_timeout_value, it) },
            timeoutHint = stringResource(R.string.singbox_probe_timeout_hint),
            actions = stringResource(R.string.singbox_actions_section),
            ping = stringResource(R.string.singbox_ping_all_button),
            refresh = stringResource(R.string.singbox_refresh_all_button),
            subscriptions = stringResource(R.string.singbox_subscriptions_section),
            restoreHint = stringResource(R.string.singbox_restore_defaults_hint),
            restore = stringResource(R.string.singbox_restore_defaults_button),
            restoreTitle = stringResource(R.string.singbox_restore_defaults_title),
            restoreConfirm = stringResource(R.string.singbox_restore_defaults_confirm),
            cancel = stringResource(R.string.singbox_cancel),
        ),
        onBack = onBack,
        onSort = { viewModel.onSortOrderChanged(if (it) SortOrder.BY_NAME else SortOrder.BY_LATENCY) },
        onDns = viewModel::onDnsPresetChanged,
        onTimeout = viewModel::onProbeTimeoutSecondsChange,
        onPing = { viewModel.onPing() },
        onRefresh = { viewModel.onRefresh() },
        onRestore = { viewModel.onRestoreDefaults() },
        snackbarHostState = snackbar,
        onMenuAction = { action ->
            if (action == "unpin") state.pinnedProfileId?.let(viewModel::onUnpinProfile)
        },
    )
}
