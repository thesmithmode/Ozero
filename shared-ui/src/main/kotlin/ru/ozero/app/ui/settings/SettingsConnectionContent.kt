package ru.ozero.app.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal data class SettingsRadioOption(
    val label: String,
    val selected: Boolean,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val tag: String? = null,
)

internal data class SettingsConnectionContentModel(
    val heading: String,
    val headingTag: String?,
    val error: String?,
    val trafficTitle: String,
    val trafficSummary: String,
    val trafficOptions: List<SettingsRadioOption>,
    val engineTitle: String,
    val engineSummary: String,
    val engineOptions: List<SettingsRadioOption>,
    val links: List<SettingsOverviewLink>,
)

@Composable
internal fun SettingsConnectionContent(model: SettingsConnectionContentModel) {
    SectionHeader(model.heading, model.headingTag)
    model.error?.let { error ->
        Text(
            error, color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    SubsectionLabel(model.trafficTitle)
    ConnectionSummary(model.trafficSummary)
    model.trafficOptions.forEach { ConnectionOption(it) }
    SubsectionLabel(model.engineTitle)
    ConnectionSummary(model.engineSummary)
    model.engineOptions.forEach { ConnectionOption(it) }
    model.links.forEach { link ->
        NavRow(link.title, link.summary, tag = link.tag, onClick = link.onClick)
    }
}

@Composable
private fun ConnectionSummary(summary: String) {
    Text(
        summary, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
}

@Composable
private fun ConnectionOption(option: SettingsRadioOption) {
    RadioRow(option.selected, option.label, tag = option.tag, enabled = option.enabled, onClick = option.onClick)
}
