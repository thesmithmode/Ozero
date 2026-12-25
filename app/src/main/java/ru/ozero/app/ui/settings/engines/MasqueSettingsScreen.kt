package ru.ozero.app.ui.settings.engines

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.enginemasque.MasqueTransport

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MasqueSettingsScreen(
    onBack: () -> Unit,
    viewModel: MasqueSettingsViewModel = hiltViewModel(),
    contentHeader: @Composable () -> Unit = {},
    titleRes: Int = R.string.masque_title,
) {
    BackHandler(onBack = onBack)
    val state by viewModel.state.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(titleRes)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.settings_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            contentHeader()
            MasqueSettingsContent(
                registered = state.registered,
                enabled = state.loaded && !state.busy,
                busy = state.busy,
                canClear = state.registered || state.error,
                error = if (state.error) stringResource(R.string.masque_error) else null,
                transport = MasqueChoice.valueOf(state.transport.name),
                autoEnabled = state.autoEnabled,
                onRegister = { viewModel.register() },
                onClear = { viewModel.clear() },
                onTransport = { viewModel.selectTransport(MasqueTransport.valueOf(it.name)) },
                onAuto = viewModel::setAutoEnabled,
                modifier = Modifier.weight(1f).fillMaxSize(),
                labels = MasqueLabels(
                    summary = stringResource(R.string.masque_summary),
                    registered = stringResource(R.string.masque_registered),
                    notRegistered = stringResource(R.string.masque_not_registered),
                    working = stringResource(R.string.masque_working),
                    register = stringResource(R.string.masque_register),
                    clear = stringResource(R.string.masque_clear),
                    clearWarning = stringResource(R.string.masque_clear_warning),
                    transport = stringResource(R.string.masque_transport),
                    auto = stringResource(R.string.masque_auto),
                    autoEnabled = stringResource(R.string.masque_auto_enabled),
                    consent = stringResource(R.string.masque_consent),
                    terms = stringResource(R.string.masque_terms),
                    accept = stringResource(R.string.masque_accept),
                    cancel = stringResource(R.string.masque_cancel),
                ),
            )
        }
    }
}
