package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.enginescore.settings.ByeDpiUiSettings

data class ByeDpiScreenLabels(
    val modeTitle: String, val simple: String, val command: String,
    val uiHint: String, val commandHint: String, val argsDescription: String,
    val save: String, val reset: String, val strategy: String, val strategySummary: String,
)

val BYEDPI_DNS_PRESETS: List<Pair<String, List<String>>> = listOf(
    "Google" to listOf("8.8.8.8", "8.8.4.4"),
    "Cloudflare" to listOf("1.1.1.1", "1.0.0.1"),
    "Quad9" to listOf("9.9.9.9", "149.112.112.112"),
    "NextDNS" to listOf("45.90.28.168", "45.90.30.168"),
    "AdGuard" to listOf("94.140.14.14", "94.140.15.15"),
    "ControlD" to listOf("76.76.2.0", "76.76.10.0"),
)

data class ByeDpiDnsState(
    val text: String, val title: String, val description: String, val automatic: String,
    val fieldLabel: String, val onPreset: (List<String>) -> Unit, val onChange: (String) -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedByeDpiSettingsScreen(
    labels: ByeDpiScreenLabels,
    uiLabels: Map<String, String>,
    useUiMode: Boolean,
    uiSettings: ByeDpiUiSettings,
    args: String,
    enabled: Boolean,
    saveEnabled: Boolean,
    resetEnabled: Boolean,
    onModeChange: (Boolean) -> Unit,
    onUiChange: (ByeDpiUiSettings) -> Unit,
    onArgsChange: (String) -> Unit,
    onSave: () -> Unit,
    onReset: () -> Unit,
    onBack: (() -> Unit)?,
    onStrategy: (() -> Unit)?,
    commandStatus: String,
    dns: ByeDpiDnsState,
    modifier: Modifier = Modifier,
    error: String? = null,
    loading: Boolean = false,
) {
    @Composable fun Content(padding: PaddingValues) {
        if (loading) {
            Column(
                Modifier.fillMaxSize().padding(padding), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) { CircularProgressIndicator() }
        } else {
            Column(
                modifier.fillMaxSize().padding(padding).padding(16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ByeDpiModeSelector(labels.modeTitle, labels.simple, labels.command, useUiMode, onModeChange, enabled)
                Text(if (useUiMode) labels.uiHint else labels.commandHint, style = MaterialTheme.typography.bodySmall)
                if (useUiMode) {
                    SharedByeDpiUiModeSection(uiSettings, uiLabels, enabled = enabled, onChange = onUiChange)
                } else {
                    ByeDpiCommandFields(labels.argsDescription, args, onArgsChange, enabled, commandStatus)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                ByeDpiSaveResetActions(labels, saveEnabled, resetEnabled, onSave, onReset)
                ByeDpiDnsFields(dns, enabled)
                onStrategy?.let {
                    ByeDpiStrategyAction(labels, it)
                }
            }
        }
    }
    if (onBack != null) {
        Scaffold(modifier = Modifier.testTag("byedpi_settings"), topBar = {
            TopAppBar(title = { Text("ByeDPI") }, navigationIcon = {
                IconButton(onClick = onBack, modifier = Modifier.testTag("byedpi_back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                }
            })
        }) { Content(it) }
    } else {
        Content(PaddingValues())
    }
}

@Composable
private fun ByeDpiCommandFields(
    description: String,
    args: String,
    onArgsChange: (String) -> Unit,
    enabled: Boolean,
    commandStatus: String,
) {
    Text(description, style = MaterialTheme.typography.bodyMedium)
    OutlinedTextField(
        args, onArgsChange, Modifier.fillMaxWidth().testTag("byedpi_args_field"),
        enabled = enabled, label = { Text("ByeDPI args") }, minLines = 2,
    )
    Text(commandStatus, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ByeDpiSaveResetActions(
    labels: ByeDpiScreenLabels,
    saveEnabled: Boolean,
    resetEnabled: Boolean,
    onSave: () -> Unit,
    onReset: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = onSave, enabled = saveEnabled,
            modifier = Modifier.weight(1f).testTag("byedpi_save_btn"),
        ) { Text(labels.save) }
        OutlinedButton(
            onClick = onReset, enabled = resetEnabled,
            modifier = Modifier.weight(1f).testTag("byedpi_reset_btn"),
        ) { Text(labels.reset) }
    }
}

@Composable
private fun ByeDpiStrategyAction(labels: ByeDpiScreenLabels, onStrategy: () -> Unit) {
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    Button(
        onClick = onStrategy, modifier = Modifier.fillMaxWidth().testTag("byedpi_open_strategy_test_btn"),
    ) { Text(labels.strategy) }
    Text(labels.strategySummary, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ByeDpiDnsFields(dns: ByeDpiDnsState, enabled: Boolean) {
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    Text(dns.title, style = MaterialTheme.typography.titleSmall)
    Text(dns.description, style = MaterialTheme.typography.bodySmall)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            FilterChip(
                enabled = enabled,
                selected = dns.text.isBlank(), onClick = { dns.onPreset(emptyList()) },
                label = { Text(dns.automatic) },
                modifier = Modifier.testTag("byedpi_dns_preset_auto"),
            )
        }
        items(BYEDPI_DNS_PRESETS) { (label, servers) ->
            FilterChip(
                enabled = enabled,
                selected = dns.text.trim() == servers.joinToString(", "),
                onClick = { dns.onPreset(servers) }, label = { Text(label) },
            )
        }
    }
    OutlinedTextField(
        dns.text, dns.onChange, Modifier.fillMaxWidth().testTag("byedpi_dns_field"),
        enabled = enabled,
        label = { Text(dns.fieldLabel) }, singleLine = true,
    )
}
