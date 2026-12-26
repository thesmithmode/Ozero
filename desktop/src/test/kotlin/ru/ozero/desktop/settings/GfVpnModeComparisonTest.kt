package ru.ozero.desktop.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.GfVpnModeComparisonFixture
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class GfVpnModeComparisonTest {
    @Test
    fun serverModesAt360Dp() = runComposeUiTest {
        val selection = mutableStateOf("auto")
        setContent {
            OzeroDesktopTheme {
                GfVpnModeComparisonFixture(desktopString("gfvpn_country")) {
                    DesktopGfVpnServerModes(selection.value, true) { selection.value = it }
                }
            }
        }
        val viewport = onNodeWithTag("gfvpn_modes_360").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        onNodeWithText("Режим выбора сервера").assertIsDisplayed()
        onNodeWithText("Авто").assertIsSelected()
        onNodeWithText("Выберите режим подбора", substring = true).assertIsDisplayed()
        onNodeWithText("Страна или группа").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "gfvpn-modes-360.png")
        onNodeWithText("Белый список (Россия)").performClick().assertIsSelected()
        saveComparisonScreenshot(viewport, "gfvpn-whitelist-360.png")
        assertEquals("whitelist-ru", selection.value)
    }
}
