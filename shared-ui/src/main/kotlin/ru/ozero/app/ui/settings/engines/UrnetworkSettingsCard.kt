package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroPalette

/** Disconnected content from the Android URnetwork settings screen. */
@Composable
fun UrnetworkDisconnectedContent(
    balance: @Composable () -> Unit,
    connectFirst: @Composable () -> Unit,
    settings: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    banner: (@Composable () -> Unit)? = null,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        banner?.invoke()
        balance()
        connectFirst()
        settings()
    }
}

/** Android's settings card layout; platform adapters provide only supported controls. */
@Composable
fun UrnetworkSettingsCard(
    traffic: @Composable () -> Unit,
    mode: @Composable () -> Unit,
    checkIp: @Composable () -> Unit,
    provide: (@Composable () -> Unit)? = null,
) {
    UrnetworkSettingsFrame {
        provide?.invoke()
        traffic()
        UrnetworkSectionDivider()
        mode()
        UrnetworkSectionDivider()
        checkIp()
    }
}

/** Android traffic row, with optional navigation and platform-provided loading/error details. */
@Composable
fun UrnetworkSharedTrafficRow(
    title: String,
    value: @Composable () -> Unit,
    onClick: (() -> Unit)? = null,
) {
    val action = if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)
    Row(
        modifier = Modifier.fillMaxWidth().then(action).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = OzeroPalette.Text)
            value()
        }
        if (onClick != null) {
            Text("›", style = MaterialTheme.typography.bodyLarge, color = OzeroPalette.Text3)
        }
    }
}
