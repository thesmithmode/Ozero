package ru.ozero.shared.routingui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

@Composable
fun AllAppsLanControl(
    allAppsLabel: String,
    bypassLanLabel: String,
    bypassLan: Boolean,
    onBypassLanChange: (Boolean) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(allAppsLabel)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(bypassLanLabel, Modifier.weight(1f))
            Switch(
                checked = bypassLan,
                onCheckedChange = onBypassLanChange,
                modifier = Modifier.testTag("split_tunnel_bypass_lan"),
            )
        }
    }
}
