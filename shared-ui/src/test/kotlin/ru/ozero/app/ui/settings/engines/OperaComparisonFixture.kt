package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun OperaComparisonFixture() {
    var region by remember { mutableStateOf("EU") }
    var selection by remember { mutableStateOf("FASTEST") }
    var automatic by remember { mutableStateOf(false) }
    OzeroTheme {
        Surface {
            Box(Modifier.size(360.dp, 700.dp).testTag("opera_comparison_viewport")) {
                OperaSettingsContent(
                    labels = OperaLabels(
                        summary = "VPN and SOCKS5 through Opera.",
                        auto = "Use in automatic mode",
                        region = "Region",
                        selection = "Server selection",
                        automatic = "Automatic",
                        servers = "Regional servers",
                        checking = "Checking servers…",
                        failed = "Could not load servers",
                        retry = "Check servers",
                        empty = "No servers found",
                        regions = listOf("EU" to "Europe", "AS" to "Asia", "AM" to "Americas"),
                        strategies = listOf("FIRST" to "First", "RANDOM" to "Random", "FASTEST" to "Fastest"),
                        selectedServer = null,
                    ),
                    autoEnabled = automatic,
                    region = region,
                    selection = selection,
                    serverAddress = null,
                    loading = false,
                    failed = false,
                    servers = emptyList(),
                    onAuto = { automatic = it },
                    onRegion = { region = it },
                    onSelection = { selection = it },
                    onAddress = {},
                    onRetry = {},
                )
            }
        }
    }
}
