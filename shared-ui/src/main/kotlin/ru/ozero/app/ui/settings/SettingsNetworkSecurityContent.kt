package ru.ozero.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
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
)

internal data class SettingsNetworkContentModel(
    val heading: String,
    val headingTag: String? = null,
    val ipv6: SettingsSwitchOption,
    val error: String? = null,
    val allowedApps: SettingsOverviewLink,
)

internal data class SettingsSecurityContentModel(
    val heading: String,
    val headingTag: String? = null,
    val autoStart: SettingsSwitchOption,
    val killSwitch: SettingsSwitchOption,
    val alwaysOn: AlwaysOnVpnModel? = null,
)

internal data class AlwaysOnVpnModel(
    val dismissed: Boolean,
    val title: String,
    val body: String,
    val configure: String,
    val onDismiss: () -> Unit,
    val onConfigure: () -> Unit,
)

@Composable
internal fun SettingsNetworkContent(model: SettingsNetworkContentModel) {
    SectionHeader(model.heading, model.headingTag)
    SettingsSwitchContent(model.ipv6)
    model.error?.let { SettingsError(it) }
    model.allowedApps.let { link ->
        NavRow(link.title, link.summary, tag = link.tag, onClick = link.onClick)
    }
}

@Composable
internal fun SettingsError(error: String) {
    Text(
        error, color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
internal fun SettingsSecurityContent(model: SettingsSecurityContentModel) {
    SectionHeader(model.heading, model.headingTag)
    SettingsSwitchContent(model.autoStart)
    SettingsSwitchContent(model.killSwitch)
    val alwaysOn = model.alwaysOn
    if (model.killSwitch.checked && alwaysOn != null && !alwaysOn.dismissed) {
        AlwaysOnVpnBanner(alwaysOn)
    }
}

@Composable
private fun AlwaysOnVpnBanner(model: AlwaysOnVpnModel) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 4.dp, bottom = 0.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = model.title,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = model.body,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            IconButton(onClick = model.onDismiss) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = null,
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = 8.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = model.onConfigure) {
                Text(model.configure)
            }
        }
    }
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
        onCheckedChange = option.onCheckedChange,
    )
}
