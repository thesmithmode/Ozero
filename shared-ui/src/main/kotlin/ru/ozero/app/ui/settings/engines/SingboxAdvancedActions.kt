package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal data class SingboxAdvancedActionState(
    val showProbe: Boolean,
    val canEdit: Boolean,
    val running: Boolean,
    val cleanupPending: Boolean,
    val total: Int,
    val pending: Int,
    val error: String?,
    val canRefresh: Boolean,
)

internal data class SingboxAdvancedActionLabels(
    val title: String,
    val probe: String,
    val stop: String,
    val retryStop: String,
    val refresh: String,
)

@Composable
internal fun SingboxAdvancedActions(
    state: SingboxAdvancedActionState,
    labels: SingboxAdvancedActionLabels,
    colors: ButtonColors,
    onProbe: () -> Unit,
    onStop: () -> Unit,
    onRefresh: () -> Unit,
) {
    Text(labels.title, style = MaterialTheme.typography.labelLarge)
    Spacer(Modifier.height(8.dp))
    if (state.showProbe || state.running || state.cleanupPending) {
        Column {
            OutlinedButton(
                onClick = {
                    if (state.running || state.cleanupPending) {
                        onStop()
                    } else {
                        onProbe()
                    }
                },
                enabled = state.canEdit || state.running || state.cleanupPending,
                modifier = Modifier.fillMaxWidth().testTag("singbox_adv_ping_all"),
                shape = RoundedCornerShape(16.dp),
                colors = colors,
            ) {
                Text(
                    when {
                        state.cleanupPending -> labels.retryStop
                        state.running -> labels.stop
                        else -> labels.probe
                    }
                )
            }
            if (state.running && state.total > 0) {
                val completed = (state.total - state.pending).coerceIn(0, state.total)
                LinearProgressIndicator(progress = {
                    completed.toFloat() / state.total
                }, modifier = Modifier.fillMaxWidth())
                Text("$completed / ${state.total}", style = MaterialTheme.typography.bodySmall)
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    Spacer(Modifier.height(8.dp))
    Button(
        onClick = onRefresh,
        enabled = state.canEdit && state.canRefresh,
        modifier = Modifier.fillMaxWidth().testTag("singbox_adv_refresh_all"),
    ) { Text(labels.refresh) }
}
