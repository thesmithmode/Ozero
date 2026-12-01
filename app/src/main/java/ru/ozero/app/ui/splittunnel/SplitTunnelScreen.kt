package ru.ozero.app.ui.splittunnel

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.shared.routingui.RoutingAppRow
import ru.ozero.shared.routingui.RoutingModeOption
import ru.ozero.shared.routingui.RoutingModePresentation
import ru.ozero.shared.routingui.SplitTunnelContent
import ru.ozero.shared.routingui.SplitTunnelContentLabels

@Composable
fun SplitTunnelScreen(
    onBack: () -> Unit,
    viewModel: SplitTunnelViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onResume()
    }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        viewModel.onQuery("")
    }

    SplitTunnelScreenContent(
        state = state,
        onBack = onBack,
        onModeChange = viewModel::onModeChange,
        onToggleApp = viewModel::onToggleApp,
        onQuery = viewModel::onQuery,
        onClearAll = viewModel::onClearAll,
        iconLoader = viewModel::loadIcon,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SplitTunnelScreenContent(
    state: SplitTunnelUiState,
    onBack: () -> Unit,
    onModeChange: (SplitTunnelMode) -> Unit,
    onToggleApp: (String, Boolean) -> Unit,
    onQuery: (String) -> Unit,
    onClearAll: () -> Unit = {},
    iconLoader: suspend (String) -> ImageBitmap? = { null },
) {
    Scaffold(
        modifier = Modifier.testTag(SplitTunnelTestTags.SCREEN),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.split_tunnel_title))
                        if (state is SplitTunnelUiState.Content && state.selectedCount > 0) {
                            Text(
                                text = stringResource(R.string.split_tunnel_selected_count, state.selectedCount),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                modifier = Modifier.testTag(SplitTunnelTestTags.SELECTED_COUNT),
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag(SplitTunnelTestTags.BACK)) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.split_tunnel_back),
                        )
                    }
                },
                actions = {
                    if (state is SplitTunnelUiState.Content && state.selectedCount > 0) {
                        TextButton(onClick = onClearAll, modifier = Modifier.testTag(SplitTunnelTestTags.CLEAR_ALL)) {
                            Text(stringResource(R.string.split_tunnel_clear_all))
                        }
                    }
                },
            )
        },
    ) { padding ->
        val content = state as? SplitTunnelUiState.Content
        val modes = androidModes()
        SplitTunnelContent(
            options = modes.map { it.option },
            selectedModeId = content?.mode?.name.orEmpty(),
            query = content?.query.orEmpty(),
            apps = content?.apps.orEmpty().map {
                RoutingAppRow(
                    id = it.packageName,
                    label = it.label,
                    detail = it.packageName,
                    isSystem = it.isSystem,
                    selected = it.included,
                    icon = it.icon,
                )
            },
            selectedCount = content?.selectedCount ?: 0,
            editable = content?.editable ?: false,
            labels = SplitTunnelContentLabels(
                search = stringResource(R.string.split_tunnel_search_hint),
                noApps = stringResource(R.string.split_tunnel_no_apps),
                systemApp = stringResource(R.string.split_tunnel_system_app),
                disabled = stringResource(R.string.split_tunnel_disabled_banner),
                unavailable = stringResource(R.string.split_tunnel_disabled_banner),
                selected = stringResource(R.string.split_tunnel_short_all),
                available = stringResource(R.string.split_tunnel_short_all),
                unavailableMode = stringResource(R.string.split_tunnel_disabled_banner),
            ),
            onModeChange = { id -> modes.firstOrNull { it.id == id }?.let { mode -> onModeChange(mode.androidMode) } },
            onQueryChange = onQuery,
            onToggleApp = onToggleApp,
            onClearAll = onClearAll,
            showClearAll = false,
            iconLoader = iconLoader,
            selectedModeDescription = when (content?.mode) {
                SplitTunnelMode.ALL -> stringResource(R.string.split_tunnel_mode_all_description)
                SplitTunnelMode.BYPASS_LAN -> stringResource(R.string.split_tunnel_mode_bypass_lan_description)
                else -> null
            },
            loading = state is SplitTunnelUiState.Loading,
            modePresentation = RoutingModePresentation.Segmented,
            modifier = Modifier.fillMaxSize().padding(padding),
        )
    }
}

private data class AndroidRoutingMode(
    val androidMode: SplitTunnelMode,
    val option: RoutingModeOption,
)

@Composable
private fun androidModes(): List<AndroidRoutingMode> = listOf(
    AndroidRoutingMode(
        SplitTunnelMode.ALLOWLIST,
        RoutingModeOption(
            id = "ALLOWLIST",
            label = stringResource(R.string.split_tunnel_short_allowlist),
            description = "",
        ),
    ),
    AndroidRoutingMode(
        SplitTunnelMode.ALL,
        RoutingModeOption(
            id = "ALL",
            label = stringResource(R.string.split_tunnel_short_all),
            description = stringResource(R.string.split_tunnel_mode_all_description),
        ),
    ),
    AndroidRoutingMode(
        SplitTunnelMode.BLOCKLIST,
        RoutingModeOption(
            id = "BLOCKLIST",
            label = stringResource(R.string.split_tunnel_short_blocklist),
            description = "",
        ),
    ),
)
