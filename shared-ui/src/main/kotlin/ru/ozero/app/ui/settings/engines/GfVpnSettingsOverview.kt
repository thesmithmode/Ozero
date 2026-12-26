package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

data class GfVpnOverviewLabels(
    val summary: String,
    val availability: String,
    val editingWarning: String?,
    val splitTunnel: String,
)

/** The shared gfVPN overview; platform-specific connection controls remain in their own slots. */
@Composable
fun GfVpnSettingsOverview(
    labels: GfVpnOverviewLabels,
    splitTunnelEnabled: Boolean,
    onOpenSplitTunnel: () -> Unit,
    modes: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(labels.summary, style = MaterialTheme.typography.bodyMedium)
        Text(labels.availability)
        if (labels.editingWarning != null) Text(labels.editingWarning)
        OutlinedButton(onClick = onOpenSplitTunnel, enabled = splitTunnelEnabled) { Text(labels.splitTunnel) }
        HorizontalDivider()
        modes()
    }
}
