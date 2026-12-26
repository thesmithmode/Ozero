package ru.ozero.app.ui.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
fun BackupActionsContent(
    warning: String?,
    exportLabel: String,
    importLabel: String,
    busy: Boolean,
    enabled: Boolean,
    importOnly: Boolean,
    onExport: () -> Unit,
    onImport: () -> Unit,
    modifier: Modifier = Modifier,
    progressModifier: Modifier = Modifier,
    extraActions: @Composable () -> Unit = {},
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (warning != null) {
            Text(
                warning,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
        }
        if (busy) {
            CircularProgressIndicator(modifier = progressModifier.align(Alignment.CenterHorizontally))
        } else {
            if (!importOnly) {
                Button(onClick = onExport, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
                    Text(exportLabel, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                }
            }
            OutlinedButton(onClick = onImport, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
                Text(importLabel, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            }
            extraActions()
        }
    }
}
