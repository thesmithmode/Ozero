package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal data class FptnSniContentState(
    val draft: String,
    val title: String,
    val description: String,
    val hint: String,
    val reset: String,
    val save: String,
    val enabled: Boolean = true,
    val resetEnabled: Boolean = true,
    val saveEnabled: Boolean = true,
    val supportingText: String? = null,
    val error: Boolean = false,
)

@Composable
internal fun FptnSniContent(
    state: FptnSniContentState,
    onChange: (String) -> Unit,
    onReset: () -> Unit,
    onSave: () -> Unit,
) {
    Spacer(Modifier.height(12.dp))
    Text(state.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Text(
        state.description, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
    )
    val supporting: (@Composable () -> Unit)? = state.supportingText?.let { text ->
        { Text(text) }
    }
    OutlinedTextField(
        value = state.draft, onValueChange = onChange,
        label = { Text(state.hint) },
        supportingText = supporting,
        isError = state.error, enabled = state.enabled, singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("fptn_sni_field"),
    )
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = onReset, enabled = state.enabled && state.resetEnabled,
            modifier = Modifier.weight(1f).testTag("fptn_sni_reset"),
        ) { Text(state.reset) }
        TextButton(
            onClick = onSave, enabled = state.enabled && state.saveEnabled,
            modifier = Modifier.testTag("fptn_sni_save"),
        ) { Text(state.save) }
    }
}

@Composable
internal fun FptnStatusCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Text(
            message, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
    }
}
