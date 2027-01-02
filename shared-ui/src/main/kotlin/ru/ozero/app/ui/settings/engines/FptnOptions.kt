package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal data class FptnOption(val label: String, val selected: Boolean, val tag: String, val select: () -> Unit)
internal data class FptnCategories(
    val options: List<FptnOption>,
    val variantTitle: String?,
    val variants: List<FptnOption>,
    val warning: String?,
)
internal data class FptnSniEditor(
    val state: FptnSniContentState,
    val change: (String) -> Unit,
    val reset: () -> Unit,
    val save: () -> Unit,
)
internal data class FptnExperimental(
    val button: String, val title: String, val reconnectHeader: String,
    val networkLabel: String, val ipLabel: String, val attemptsHeader: String,
    val attemptsLabel: @Composable (Int) -> String, val pauseLabel: @Composable (Int) -> String,
    val othersHeader: String,
    val resetLabel: String, val saveLabel: String, val cancelLabel: String,
    val network: Boolean, val ip: Boolean, val attempts: Int, val pause: Int, val reset: Boolean,
    val save: (Boolean, Boolean, Int, Int, Boolean) -> Unit,
)

@Composable
internal fun FptnCategoryContent(categories: FptnCategories) {
    categories.options.forEach { option -> FptnOptionRow(option, false) }
    categories.variantTitle?.let {
        Text(
            it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 40.dp, top = 8.dp),
        )
    }
    categories.variants.forEach { option -> FptnOptionRow(option, true) }
    categories.warning?.let {
        Text(
            it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(start = 40.dp, top = 4.dp, bottom = 4.dp),
        )
    }
}

@Composable
private fun FptnOptionRow(option: FptnOption, nested: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = option.selected, role = Role.RadioButton, onClick = option.select)
            .padding(
                start = if (nested) 32.dp else 0.dp, end = 16.dp,
                top = if (nested) 2.dp else 4.dp, bottom = if (nested) 2.dp else 4.dp,
            ).testTag(option.tag)
            .radioChoiceSemantics(option.label, option.selected),
    ) {
        RadioButton(selected = option.selected, onClick = null, modifier = Modifier.minimumInteractiveComponentSize())
        Text(option.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
internal fun FptnExperimentalDialog(model: FptnExperimental, dismiss: () -> Unit) {
    var network by remember { mutableStateOf(model.network) }
    var ip by remember { mutableStateOf(model.ip) }
    var attempts by remember { mutableStateOf(model.attempts) }
    var pause by remember { mutableStateOf(model.pause) }
    var reset by remember { mutableStateOf(model.reset) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(model.title) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(model.reconnectHeader, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            FptnSwitchRow(model.networkLabel, network, { network = it }, "fptn_exp_reconnect_network")
            FptnSwitchRow(model.ipLabel, ip, { ip = it }, "fptn_exp_reconnect_ip")
            Spacer(Modifier.height(4.dp))
            Text(model.attemptsHeader, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(model.attemptsLabel(attempts), style = MaterialTheme.typography.bodyMedium)
            Slider(
                attempts.toFloat(), { attempts = it.toInt() }, valueRange = 1f..10f, steps = 8,
                modifier = Modifier.testTag("fptn_exp_max_attempts"),
            )
            Text(model.pauseLabel(pause), style = MaterialTheme.typography.bodyMedium)
            Slider(
                pause.toFloat(), { pause = it.toInt() }, valueRange = 1f..10f, steps = 8,
                modifier = Modifier.testTag("fptn_exp_pause_seconds"),
            )
            Spacer(Modifier.height(4.dp))
            Text(model.othersHeader, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            FptnSwitchRow(model.resetLabel, reset, { reset = it }, "fptn_exp_reset_server")
        }
    }, confirmButton = {
        TextButton(
            onClick = {
                model.save(network, ip, attempts, pause, reset)
                dismiss()
            },
            modifier = Modifier.testTag("fptn_exp_save"),
        ) { Text(model.saveLabel) }
    }, dismissButton = {
        TextButton(onClick = dismiss, modifier = Modifier.testTag("fptn_exp_cancel")) { Text(model.cancelLabel) }
    })
}

@Composable
private fun FptnSwitchRow(label: String, checked: Boolean, change: (Boolean) -> Unit, tag: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = change)
    }
}
