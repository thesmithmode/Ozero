package ru.ozero.app.ui.splittunnel

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.shared.routingui.RoutingAppRow
import ru.ozero.shared.routingui.RoutingModeOption
import ru.ozero.shared.routingui.SplitTunnelContent
import ru.ozero.shared.routingui.SplitTunnelContentLabels
import ru.ozero.shared.routingui.SplitTunnelPresentation

@Composable
fun SplitTunnelScreen(
    onBack: () -> Unit,
    viewModel: SplitTunnelViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val policy by viewModel.routingPolicy.collectAsStateWithLifecycle()
    val apps by viewModel.routingApps.collectAsStateWithLifecycle()
    var routingOpen by rememberSaveable { mutableStateOf(false) }
    BackHandler { if (routingOpen) routingOpen = false else onBack() }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onResume()
    }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        viewModel.onQuery("")
    }

    if (routingOpen) {
        AndroidRoutingPolicyScreen(
            state = policy,
            apps = apps.orEmpty(),
            editable = (state as? SplitTunnelUiState.Content)?.editable == true,
            onBack = { routingOpen = false },
            onChange = viewModel::onRoutingConfigChange,
            onReset = viewModel::resetRoutingPolicy,
            currentWriteAttempt = { viewModel.routingPolicy.value.writeAttempt },
        )
        return
    }
    val displayedMode = (state as? SplitTunnelUiState.Content)?.mode
    SplitTunnelScreenContent(
        state = state,
        onBack = onBack,
        onModeChange = viewModel::onModeChange,
        onToggleApp = { pkg, checked -> viewModel.onToggleApp(pkg, checked, displayedMode) },
        onQuery = viewModel::onQuery,
        onClearAll = { viewModel.onClearAll(displayedMode) },
        iconLoader = viewModel::loadIcon,
        onOpenRouting = { routingOpen = true },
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
    onOpenRouting: (() -> Unit)? = null,
) {
    val appSelection = (state as? SplitTunnelUiState.Content)?.takeIf {
        it.mode.requiresAppList() &&
            it.selectedCount > 0
    }
    Scaffold(
        modifier = Modifier.testTag(SplitTunnelTestTags.SCREEN),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.split_tunnel_title))
                        if (appSelection != null) {
                            Text(
                                text = stringResource(R.string.split_tunnel_selected_count, appSelection.selectedCount),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                modifier = Modifier.testTag(SplitTunnelTestTags.SELECTED_COUNT),
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag(SplitTunnelTestTags.BACK)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.split_tunnel_back))
                    }
                },
                actions = {
                    if (appSelection != null) {
                        TextButton(
                            onClick = onClearAll,
                            enabled = appSelection.editable,
                            modifier = Modifier.testTag(SplitTunnelTestTags.CLEAR_ALL),
                        ) {
                            Text(stringResource(R.string.split_tunnel_clear_all))
                        }
                    }
                },
            )
        },
    ) { padding ->
        when (state) {
            SplitTunnelUiState.Loading -> LoadingBody(padding)
            is SplitTunnelUiState.Content -> ContentBody(
                padding, state, onModeChange, onToggleApp, onQuery, iconLoader, onOpenRouting,
            )
        }
    }
}

@Composable
private fun LoadingBody(padding: PaddingValues) {
    Box(modifier = Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(modifier = Modifier.testTag(SplitTunnelTestTags.LOADING))
    }
}

@Composable
private fun ContentBody(
    padding: PaddingValues,
    state: SplitTunnelUiState.Content,
    onModeChange: (SplitTunnelMode) -> Unit,
    onToggleApp: (String, Boolean) -> Unit,
    onQuery: (String) -> Unit,
    iconLoader: suspend (String) -> ImageBitmap?,
    onOpenRouting: (() -> Unit)?,
) {
    val options = VISIBLE_MODES.map { mode ->
        RoutingModeOption(id = mode.name, label = stringResource(mode.shortLabelRes()), description = "")
    }
    val description = when (state.mode) {
        SplitTunnelMode.ALL -> stringResource(R.string.split_tunnel_mode_all_description)
        SplitTunnelMode.BYPASS_LAN -> stringResource(R.string.split_tunnel_mode_bypass_lan_description)
        SplitTunnelMode.ALLOWLIST, SplitTunnelMode.BLOCKLIST -> null
    }
    Column(modifier = Modifier.fillMaxSize().padding(padding)) {
        if (onOpenRouting != null) {
            TextButton(onClick = onOpenRouting, modifier = Modifier.padding(horizontal = 16.dp)) {
                Text(stringResource(R.string.split_tunnel_open_routing))
            }
        }
        SplitTunnelContent(
            options = options,
            selectedModeId = state.mode.name,
            query = state.query,
            apps = state.apps.map { app ->
                RoutingAppRow(
                    app.packageName, app.label, app.packageName, app.isSystem, app.included, app.icon,
                    iconRevision = app.iconRevision,
                )
            },
            selectedCount = state.selectedCount,
            editable = state.editable,
            labels = SplitTunnelContentLabels(
                search = stringResource(R.string.split_tunnel_search_hint),
                noApps = stringResource(R.string.split_tunnel_no_apps),
                systemApp = stringResource(R.string.split_tunnel_system_app),
                disabled = stringResource(R.string.split_tunnel_disabled_banner),
                unavailable = "",
                selected = "",
                available = "",
                unavailableMode = "",
            ),
            onModeChange = { id -> VISIBLE_MODES.firstOrNull { it.name == id }?.let(onModeChange) },
            onQueryChange = onQuery,
            onToggleApp = onToggleApp,
            iconLoader = iconLoader,
            presentation = SplitTunnelPresentation(
                selectedModeDescription = description,
                showSelectedModeDescription = description != null,
            ),
        )
    }
}

private val VISIBLE_MODES = listOf(
    SplitTunnelMode.ALLOWLIST,
    SplitTunnelMode.ALL,
    SplitTunnelMode.BLOCKLIST,
)

@androidx.annotation.StringRes
private fun SplitTunnelMode.shortLabelRes(): Int =
    when (this) {
        SplitTunnelMode.ALL -> R.string.split_tunnel_short_all
        SplitTunnelMode.BYPASS_LAN -> R.string.split_tunnel_short_bypass_lan
        SplitTunnelMode.ALLOWLIST -> R.string.split_tunnel_short_allowlist
        SplitTunnelMode.BLOCKLIST -> R.string.split_tunnel_short_blocklist
    }
