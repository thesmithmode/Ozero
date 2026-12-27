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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MasqueScreenContent(
    title: String,
    backLabel: String,
    onBack: () -> Unit,
    labels: MasqueLabels,
    registered: Boolean,
    enabled: Boolean,
    busy: Boolean,
    canClear: Boolean,
    error: String?,
    transport: MasqueChoice,
    autoEnabled: Boolean,
    onRegister: () -> Unit,
    onClear: () -> Unit,
    onTransport: (MasqueChoice) -> Unit,
    onAuto: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    contentHeader: @Composable () -> Unit = {},
    scrollState: ScrollState = rememberScrollState(),
    openTerms: (() -> Unit)? = null,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, backLabel) }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            contentHeader()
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
                scrollState = scrollState,
                openTerms = openTerms,
            )
        }
    }
}
