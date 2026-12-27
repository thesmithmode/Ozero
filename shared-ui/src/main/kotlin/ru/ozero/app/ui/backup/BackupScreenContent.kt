package ru.ozero.app.ui.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.common.SharedLeafScreen

@Composable
internal fun SharedBackupScreen(
    title: String,
    onBack: () -> Unit,
    warning: String?,
    exportLabel: String,
    importLabel: String,
    busy: Boolean,
    enabled: Boolean,
    importOnly: Boolean,
    snackbar: SnackbarHostState,
    exportPicker: BackupPicker<*>? = null,
    importPicker: BackupPicker<*>? = null,
    onImport: () -> Unit,
    modifier: Modifier = Modifier,
    backDescription: String? = null,
    showTopBar: Boolean = true,
) {
    var showExportDialog by rememberSaveable { mutableStateOf(false) }
    SharedLeafScreen(
        title, onBack, modifier, backDescription, showTopBar,
        snackbarHost = { SnackbarHost(snackbar, modifier = Modifier.padding(bottom = 80.dp)) },
    ) { padding ->
        BackupScreenContent(
            warning, exportLabel, importLabel, busy, enabled, importOnly,
            onExport = { showExportDialog = true },
            onImport = onImport,
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 24.dp, vertical = 16.dp)
                .verticalScroll(rememberScrollState()),
        )
    }

    if (showExportDialog && exportPicker != null) {
        BackupCategoryPicker(exportPicker) { showExportDialog = false }
    }
    if (importPicker != null) {
        BackupCategoryPicker(importPicker)
    }
}

@Composable
fun BackupScreenContent(
    warning: String?,
    exportLabel: String,
    importLabel: String,
    busy: Boolean,
    enabled: Boolean,
    importOnly: Boolean,
    onExport: () -> Unit,
    onImport: () -> Unit,
    modifier: Modifier = Modifier,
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
            CircularProgressIndicator(
                modifier = Modifier.testTag("backup-progress").align(Alignment.CenterHorizontally),
            )
        } else {
            if (!importOnly) {
                Button(onClick = onExport, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
                    Text(exportLabel)
                }
            }
            OutlinedButton(onClick = onImport, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
                Text(importLabel)
            }
        }
    }
}
