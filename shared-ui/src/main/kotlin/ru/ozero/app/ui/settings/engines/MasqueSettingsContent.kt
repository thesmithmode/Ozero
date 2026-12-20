package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal data class MasqueLabels(
    val summary: String,
    val registered: String,
    val notRegistered: String,
    val working: String,
    val register: String,
    val clear: String,
    val clearWarning: String,
    val transport: String,
    val auto: String,
    val autoEnabled: String,
    val consent: String,
    val terms: String,
    val accept: String,
    val cancel: String,
)

internal enum class MasqueChoice { AUTO, H3, H2 }

@Composable
internal fun MasqueSettingsContent(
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
    scrollState: ScrollState = rememberScrollState(),
    openTerms: (() -> Unit)? = null,
) {
    var consent by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    Column(
        modifier = modifier.padding(16.dp).verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(labels.summary, style = MaterialTheme.typography.bodyMedium)
        Text(if (registered) labels.registered else labels.notRegistered)
        if (busy) Text(labels.working)
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
        Button(onClick = { consent = true }, enabled = enabled && !registered) {
            Text(labels.register)
        }
        OutlinedButton(onClick = { clear = true }, enabled = enabled && canClear) {
            Text(labels.clear)
        }
        HorizontalDivider()
        MasqueTransportSection(labels, transport, autoEnabled, enabled, onTransport, onAuto)
    }
    if (consent) {
        MasqueConsentDialog(labels, openTerms, onDismiss = { consent = false }, onAccept = {
            consent = false
            onRegister()
        })
    }
    if (clear) {
        AlertDialog(
            onDismissRequest = { clear = false },
            title = { Text(labels.clear) },
            text = { Text(labels.clearWarning) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("masque_confirm_clear"),
                    onClick = {
                        clear = false
                        onClear()
                    },
                ) { Text(labels.clear) }
            },
            dismissButton = {
                TextButton(onClick = { clear = false }) { Text(labels.cancel) }
            },
        )
    }
}

@Composable
private fun MasqueTransportSection(
    labels: MasqueLabels,
    selectedTransport: MasqueChoice,
    autoEnabled: Boolean,
    enabled: Boolean,
    onTransport: (MasqueChoice) -> Unit,
    onAuto: (Boolean) -> Unit,
) {
    Text(labels.transport, style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MasqueChoice.entries.forEach { transport ->
            FilterChip(
                selected = selectedTransport == transport,
                onClick = { onTransport(transport) },
                label = {
                    val label = when (transport) {
                        MasqueChoice.AUTO -> labels.auto
                        MasqueChoice.H3 -> "HTTP/3"
                        MasqueChoice.H2 -> "HTTP/2"
                    }
                    Text(label)
                },
                enabled = enabled,
            )
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(labels.autoEnabled, modifier = Modifier.weight(1f))
        Switch(checked = autoEnabled, onCheckedChange = onAuto, enabled = enabled)
    }
}

@Composable
private fun MasqueConsentDialog(
    labels: MasqueLabels,
    openTerms: (() -> Unit)?,
    onDismiss: () -> Unit,
    onAccept: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(labels.register) },
        text = {
            Column {
                Text(labels.consent)
                TextButton(
                    onClick = openTerms ?: { uriHandler.openUri("https://www.cloudflare.com/application/terms/") },
                ) {
                    Text(labels.terms)
                }
            }
        },
        confirmButton = { TextButton(onClick = onAccept) { Text(labels.accept) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(labels.cancel) } },
    )
}
