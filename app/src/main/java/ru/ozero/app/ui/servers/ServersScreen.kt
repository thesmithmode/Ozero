package ru.ozero.app.ui.servers

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R

@Composable
fun ServersScreen(onBack: () -> Unit, viewModel: ServersViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)
    ServersScreenContent(
        state, onBack, viewModel::onEntrySelect, viewModel::onExitSelect,
        viewModel::onSavePair, viewModel::onClearPair,
    )
}

@Composable
fun ServersScreenContent(
    state: ServersUiState,
    onBack: () -> Unit,
    onEntrySelect: (String) -> Unit,
    onExitSelect: (String) -> Unit,
    onSavePair: () -> Unit,
    onClearPair: () -> Unit,
) {
    val context = LocalContext.current
    val sharedState = when (state) {
        ServersUiState.Loading -> SharedServersState.Loading
        ServersUiState.Empty -> SharedServersState.Empty
        is ServersUiState.Content -> state.toShared()
    }
    val labels = ServersLabels(
        title = stringResource(R.string.servers_title),
        back = stringResource(R.string.servers_back),
        empty = stringResource(R.string.servers_empty),
        entry = stringResource(R.string.servers_entry_label),
        exit = stringResource(R.string.servers_exit_label),
        save = stringResource(R.string.servers_save),
        clear = stringResource(R.string.servers_clear),
        previewTitle = stringResource(R.string.servers_preview_title),
        previewUnset = stringResource(R.string.servers_preview_unset),
        previewFormat = { a, b, c, d -> context.getString(R.string.servers_preview_format, a, b, c, d) },
    )
    SharedServersScreen(sharedState, labels, onBack, onEntrySelect, onExitSelect, onSavePair, onClearPair)
}
