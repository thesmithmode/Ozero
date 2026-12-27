package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

internal data class MasqueProfileState(
    val title: String,
    val backLabel: String,
    val onBack: () -> Unit,
    val labels: MasqueLabels,
    val registered: Boolean,
    val enabled: Boolean,
    val busy: Boolean,
    val canClear: Boolean,
    val error: String?,
    val transport: MasqueChoice,
    val autoEnabled: Boolean,
    val onRegister: () -> Unit,
    val onClear: () -> Unit,
    val onTransport: (MasqueChoice) -> Unit,
    val onAuto: (Boolean) -> Unit,
    val modifier: Modifier = Modifier,
    val scrollState: ScrollState? = null,
    val openTerms: (() -> Unit)? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MasqueScreenContent(state: MasqueProfileState, header: WarpTransportState? = null) {
    with(state) {
        Scaffold(
            modifier = modifier,
            topBar = {
                TopAppBar(
                    title = { Text(title, modifier = Modifier.testTag("masque_title")) },
                    navigationIcon = {
                        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, backLabel) }
                    },
                )
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                WarpTransportHeader(header)
                MasqueSettingsContent(
                    labels = labels,
                    registered = registered,
                    enabled = enabled,
                    busy = busy,
                    canClear = canClear,
                    error = error,
                    transport = transport,
                    autoEnabled = autoEnabled,
                    onRegister = onRegister,
                    onClear = onClear,
                    onTransport = onTransport,
                    onAuto = onAuto,
                    modifier = Modifier.weight(1f).fillMaxSize(),
                    scrollState = scrollState ?: rememberScrollState(),
                    openTerms = openTerms,
                )
            }
        }
    }
}
