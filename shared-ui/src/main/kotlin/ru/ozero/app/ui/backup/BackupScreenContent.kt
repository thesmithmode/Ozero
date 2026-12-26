package ru.ozero.app.ui.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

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
    progressModifier: Modifier = Modifier,
    scrollActions: Boolean = false,
    status: @Composable () -> Unit = {},
    extraActions: @Composable () -> Unit = {},
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        status()
        val actionsModifier = if (scrollActions) {
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
        } else {
            Modifier.fillMaxWidth()
        }
        BackupActionsContent(
            warning = warning,
            exportLabel = exportLabel,
            importLabel = importLabel,
            busy = busy,
            enabled = enabled,
            importOnly = importOnly,
            onExport = onExport,
            onImport = onImport,
            modifier = actionsModifier,
            progressModifier = progressModifier,
            extraActions = extraActions,
        )
    }
}
