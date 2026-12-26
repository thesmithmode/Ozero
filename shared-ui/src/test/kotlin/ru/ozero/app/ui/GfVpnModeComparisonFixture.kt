package ru.ozero.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.GfVpnSectionTitle
import ru.ozero.app.ui.theme.OzeroTheme

/** Use the same viewport and the actual platform-specific label and selection adapters. */
@Composable
internal fun GfVpnModeComparisonFixture(countryTitle: String, modes: @Composable () -> Unit) {
    OzeroTheme {
        Surface {
            Column(
                Modifier.size(360.dp, 340.dp).testTag("gfvpn_modes_360").padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                modes()
                HorizontalDivider()
                GfVpnSectionTitle(countryTitle)
            }
        }
    }
}
