package ru.ozero.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsCard
import ru.ozero.app.ui.settings.engines.UrnetworkSharedTrafficRow
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun UrnetworkSettingsComparisonFixture(onTraffic: () -> Unit) {
    OzeroTheme {
        Box(Modifier.size(360.dp, 300.dp).testTag("urnetwork_card_viewport")) {
            UrnetworkSettingsCard(
                traffic = {
                    UrnetworkSharedTrafficRow("Shared traffic", value = { Text("1 MB") }, onClick = onTraffic)
                },
                mode = { Text("Mode") },
                checkIp = { Text("Check IP") },
            )
        }
    }
}
