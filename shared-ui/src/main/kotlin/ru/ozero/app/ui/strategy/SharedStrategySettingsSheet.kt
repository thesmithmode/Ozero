package ru.ozero.app.ui.strategy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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

data class StrategySettingsLabels(
    val title: String,
    val empty: String,
    val requestsPerDomain: String,
    val concurrentLimit: String,
    val timeout: String,
    val delay: String,
    val useCustom: String,
    val customStrategies: String,
    val save: String,
)

@Composable
private fun CustomStrategiesSection(
    settings: StrategyTestSettings,
    onSettingsChange: (StrategyTestSettings) -> Unit,
    enabled: Boolean,
    labels: StrategySettingsLabels,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = labels.useCustom,
            style = MaterialTheme.typography.bodyMedium,
        )
        Switch(
            checked = settings.useCustomStrategies,
            onCheckedChange = { onSettingsChange(settings.copy(useCustomStrategies = it)) },
            enabled = enabled,
            modifier = Modifier.testTag("settings_use_custom_toggle"),
        )
    }
    if (settings.useCustomStrategies) {
        OutlinedTextField(
            value = settings.customStrategies,
            onValueChange = { onSettingsChange(settings.copy(customStrategies = it)) },
            enabled = enabled,
            minLines = 4,
            maxLines = 10,
            label = { Text(labels.customStrategies) },
            modifier = Modifier.fillMaxWidth().testTag("settings_custom_strategies"),
        )
    }
}

@Composable
fun SharedStrategySettingsSheet(
    settings: StrategyTestSettings,
    onSettingsChange: (StrategyTestSettings) -> Unit,
    enabled: Boolean,
    labels: StrategySettingsLabels,
) {
    var requestsPerDomainDraft by rememberSaveable { mutableStateOf(settings.requestsPerDomain.toString()) }
    var concurrentLimitDraft by rememberSaveable { mutableStateOf(settings.concurrentLimit.toString()) }
    var timeoutSecondsDraft by rememberSaveable { mutableStateOf(settings.timeoutSeconds.toString()) }
    var delayBetweenMsDraft by rememberSaveable { mutableStateOf(settings.delayBetweenMs.toString()) }

    var requestsError by rememberSaveable { mutableStateOf(false) }
    var concurrentError by rememberSaveable { mutableStateOf(false) }
    var timeoutError by rememberSaveable { mutableStateOf(false) }
    var delayError by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = labels.title,
            style = MaterialTheme.typography.titleMedium,
        )
        StrategyNumberField(
            value = requestsPerDomainDraft, onValueChange = { requestsPerDomainDraft = it },
            onErrorChange = { requestsError = it },
            error = requestsError, enabled = enabled, label = labels.requestsPerDomain, empty = labels.empty,
            tag = "settings_requests_per_domain",
        )
        StrategyNumberField(
            value = concurrentLimitDraft, onValueChange = { concurrentLimitDraft = it },
            onErrorChange = { concurrentError = it },
            error = concurrentError, enabled = enabled, label = labels.concurrentLimit, empty = labels.empty,
            tag = "settings_concurrent_limit",
        )
        StrategyNumberField(
            value = timeoutSecondsDraft, onValueChange = { timeoutSecondsDraft = it },
            onErrorChange = { timeoutError = it },
            error = timeoutError, enabled = enabled, label = labels.timeout, empty = labels.empty,
            tag = "settings_timeout",
        )
        StrategyNumberField(
            value = delayBetweenMsDraft, onValueChange = { delayBetweenMsDraft = it },
            onErrorChange = { delayError = it },
            error = delayError, enabled = enabled, label = labels.delay, empty = labels.empty,
            tag = "settings_delay",
        )
        if (!settings.evolutionMode) {
            CustomStrategiesSection(
                settings = settings, onSettingsChange = onSettingsChange, enabled = enabled, labels = labels,
            )
        }
        StrategySettingsSaveButton(
            onClick = {
                val requests = requestsPerDomainDraft.toIntOrNull()?.coerceIn(1, 20)
                val concurrent = concurrentLimitDraft.toIntOrNull()?.coerceIn(1, 50)
                val timeout = timeoutSecondsDraft.toIntOrNull()?.coerceIn(1, 15)
                val delay = delayBetweenMsDraft.toLongOrNull()?.coerceIn(0L, 5000L)
                requestsError = requests == null
                concurrentError = concurrent == null
                timeoutError = timeout == null
                delayError = delay == null
                val allFieldsValid = requests != null && concurrent != null && timeout != null && delay != null
                if (allFieldsValid) {
                    onSettingsChange(settings.withNumbers(requests, concurrent, timeout, delay))
                }
            },
            enabled = enabled,
            label = labels.save,
        )
    }
}

private fun StrategyTestSettings.withNumbers(requests: Int, concurrent: Int, timeout: Int, delay: Long) = copy(
    requestsPerDomain = requests,
    concurrentLimit = concurrent,
    timeoutSeconds = timeout,
    delayBetweenMs = delay,
)

@Composable
private fun StrategySettingsSaveButton(onClick: () -> Unit, enabled: Boolean, label: String) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag("settings_save_btn"),
    ) {
        Text(label)
    }
}

@Composable
private fun StrategyNumberField(
    value: String, onValueChange: (String) -> Unit, onErrorChange: (Boolean) -> Unit, error: Boolean, enabled: Boolean,
    label: String, empty: String, tag: String,
) {
    OutlinedTextField(
        value = value,
        onValueChange = {
            onValueChange(it)
            onErrorChange(it.isBlank())
        },
        enabled = enabled,
        isError = error,
        supportingText = if (error) {
            { Text(empty) }
        } else {
            null
        },
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}
