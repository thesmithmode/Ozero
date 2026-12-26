package ru.ozero.desktop.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.GfVpnOverviewComparisonFixture
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class GfVpnOverviewComparisonTest {
    @Test
    fun overviewAt360Dp() = runComposeUiTest {
        val selection = mutableStateOf("auto")
        var splitOpened = 0
        setContent {
            OzeroDesktopTheme {
                GfVpnOverviewComparisonFixture(
                    desktopString("desktop_gfvpn_runtime_description"),
                    desktopString("gfvpn_installed"),
                    desktopString("settings_split_tunnel_title"),
                    { splitOpened++ },
                ) { DesktopGfVpnServerModes(selection.value, true) { selection.value = it } }
            }
        }
        val viewport = onNodeWithTag("gfvpn_overview_360").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "gfvpn-overview-360.png")
        onNodeWithText("Авто").assertIsSelected()
        onNodeWithText("Раздельное туннелирование").performClick()
        assertEquals(1, splitOpened)
    }
}
