package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.shared.routingui.RoutingPolicyModel

@OptIn(ExperimentalTestApi::class)
class DesktopSplitTunnelScreenTest {
    @Test
    fun `mode descriptions remain visible in a narrow desktop window`() = runComposeUiTest {
        val description = "Трафик к локальным и специальным адресам идёт напрямую; публичный трафик — через VPN."
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 800.dp)) {
                    DesktopSplitTunnelScreen(
                        selectedMode = DesktopSplitTunnelMode.ALL,
                        onModeChange = {},
                        routingPolicy = RoutingPolicyModel(),
                        availableEngineIds = listOf("warp"),
                        routingPolicyError = null,
                        onRoutingPolicyChange = {},
                        onImportRoutingPolicy = {},
                        onExportRoutingPolicy = {},
                    )
                }
            }
        }

        onNodeWithText(description).assertIsDisplayed()
        assertEquals(
            1,
            onAllNodesWithText(description).fetchSemanticsNodes().size,
            "Card presentation already includes its description; the selected-mode detail must not repeat it below the cards.",
        )
    }
}
