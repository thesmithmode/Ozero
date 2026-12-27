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
        OutlinedTextField(
            value = requestsPerDomainDraft,
            onValueChange = {
                requestsPerDomainDraft = it
                requestsError = it.isBlank()
            },
            enabled = enabled,
            isError = requestsError,
            supportingText = if (requestsError) {
                { Text(labels.empty) }
            } else {
                null
            },
            label = { Text(labels.requestsPerDomain) },
            modifier = Modifier.fillMaxWidth().testTag("settings_requests_per_domain"),
        )
        OutlinedTextField(
            value = concurrentLimitDraft,
            onValueChange = {
                concurrentLimitDraft = it
                concurrentError = it.isBlank()
            },
            enabled = enabled,
            isError = concurrentError,
            supportingText = if (concurrentError) {
                { Text(labels.empty) }
            } else {
                null
            },
            label = { Text(labels.concurrentLimit) },
            modifier = Modifier.fillMaxWidth().testTag("settings_concurrent_limit"),
        )
        OutlinedTextField(
            value = timeoutSecondsDraft,
            onValueChange = {
                timeoutSecondsDraft = it
                timeoutError = it.isBlank()
            },
            enabled = enabled,
            isError = timeoutError,
            supportingText = if (timeoutError) {
                { Text(labels.empty) }
            } else {
                null
            },
            label = { Text(labels.timeout) },
            modifier = Modifier.fillMaxWidth().testTag("settings_timeout"),
        )
        OutlinedTextField(
            value = delayBetweenMsDraft,
            onValueChange = {
                delayBetweenMsDraft = it
                delayError = it.isBlank()
            },
            enabled = enabled,
            isError = delayError,
            supportingText = if (delayError) {
                { Text(labels.empty) }
            } else {
                null
            },
            label = { Text(labels.delay) },
            modifier = Modifier.fillMaxWidth().testTag("settings_delay"),
        )
        if (!settings.evolutionMode) {
            CustomStrategiesSection(
                settings = settings, onSettingsChange = onSettingsChange, enabled = enabled, labels = labels,
            )
        }
        Button(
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
                    onSettingsChange(
                        settings.copy(
                            requestsPerDomain = requests,
                            concurrentLimit = concurrent,
                            timeoutSeconds = timeout,
                            delayBetweenMs = delay,
                        ),
                    )
                }
            },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().testTag("settings_save_btn"),
        ) {
            Text(labels.save)
        }
    }
}
