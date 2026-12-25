package ru.ozero.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceFrame
import ru.ozero.app.ui.settings.engines.UrnetworkBalanceRow
import ru.ozero.app.ui.settings.engines.UrnetworkTrafficProgressBar
import ru.ozero.app.ui.theme.OzeroTheme

@Composable
internal fun UrnetworkBalanceComparisonFixture() {
    OzeroTheme {
        Surface {
            Box(Modifier.size(360.dp, 300.dp).testTag("urnetwork_balance_360").padding(16.dp)) {
                UrnetworkBalanceFrame("Balance") {
                    UrnetworkTrafficProgressBar(20, 5, 25, 50, "Used", "Pending", "Available")
                    UrnetworkBalanceRow("Available", "25 B", highlight = true)
                    UrnetworkBalanceRow("Used", "20 B")
                    UrnetworkBalanceRow("Pending", "5 B")
                    UrnetworkBalanceRow("Daily allocation", "50 B")
                }
            }
        }
    }
}
