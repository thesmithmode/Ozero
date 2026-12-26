package ru.ozero.desktop.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.GfVpnCountryComparisonFixture
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class GfVpnCountryComparisonTest {
    @Test
    fun countryListAt360Dp() = runComposeUiTest {
        val selection = mutableStateOf("auto")
        setContent { OzeroDesktopTheme { GfVpnCountryComparisonFixture(selection) } }
        val viewport = onNodeWithTag("gfvpn_country_360").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        saveComparisonScreenshot(viewport, "gfvpn-countries-360.png")
        onNodeWithText("🇷🇺 Россия — серверов: 2").performClick()
        onNodeWithText("Любой сервер группы").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "gfvpn-country-selected-360.png")
        assertEquals("RU", selection.value)
    }
}
