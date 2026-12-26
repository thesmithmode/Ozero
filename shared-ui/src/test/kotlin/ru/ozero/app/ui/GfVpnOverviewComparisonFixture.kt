package ru.ozero.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.GfVpnOverviewLabels
import ru.ozero.app.ui.settings.engines.GfVpnSettingsOverview
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun GfVpnOverviewComparisonFixture(
    summary: String,
    availability: String,
    splitTunnelLabel: String,
    onSplitTunnel: () -> Unit,
    modes: @Composable () -> Unit,
) {
    OzeroTheme {
        Surface(Modifier.size(360.dp, 720.dp).testTag("gfvpn_overview_360")) {
            androidx.compose.foundation.layout.Box(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                GfVpnSettingsOverview(
                    GfVpnOverviewLabels(summary, availability, null, splitTunnelLabel), true, onSplitTunnel, modes,
                )
            }
        }
    }
}
