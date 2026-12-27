package ru.ozero.app.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal data class SettingsSwitchOption(
    val title: String,
    val summary: String,
    val checked: Boolean,
    val onCheckedChange: (Boolean) -> Unit,
    val enabled: Boolean = true,
    val tag: String? = null,
    val switchTag: String? = null,
    val detail: String? = null,
)

internal data class SettingsNetworkContentModel(
    val heading: String,
    val headingTag: String? = null,
    val ipv6: SettingsSwitchOption,
    val error: String? = null,
    val extraLinks: List<SettingsOverviewLink> = emptyList(),
    val allowedApps: SettingsOverviewLink,
)

internal data class SettingsSecurityContentModel(
    val heading: String,
    val headingTag: String? = null,
    val autoStart: SettingsSwitchOption,
    val killSwitch: SettingsSwitchOption,
)

@Composable
internal fun SettingsNetworkContent(model: SettingsNetworkContentModel) {
    SectionHeader(model.heading, model.headingTag)
    SettingsSwitchContent(model.ipv6)
    model.error?.let {
        Text(
            it, color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    (model.extraLinks + model.allowedApps).forEach { link ->
        NavRow(link.title, link.summary, tag = link.tag, onClick = link.onClick)
    }
}

@Composable
internal fun SettingsSecurityContent(model: SettingsSecurityContentModel, banner: @Composable () -> Unit = {}) {
    SectionHeader(model.heading, model.headingTag)
    SettingsSwitchContent(model.autoStart)
    SettingsSwitchContent(model.killSwitch)
    banner()
}

@Composable
internal fun SettingsSwitchContent(option: SettingsSwitchOption) {
    SwitchRow(
        title = option.title,
        summary = option.summary,
        checked = option.checked,
        tag = option.tag,
        enabled = option.enabled,
        switchTestTag = option.switchTag,
        detail = option.detail,
        onCheckedChange = option.onCheckedChange,
    )
}
