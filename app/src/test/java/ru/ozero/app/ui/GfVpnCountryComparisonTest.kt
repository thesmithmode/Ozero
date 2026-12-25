package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-rRU-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GfVpnCountryComparisonTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun countryListAt360Dp() {
        lateinit var view: View
        val selection = mutableStateOf("auto")
        rule.setContent {
            view = LocalView.current
            GfVpnCountryComparisonFixture(selection)
        }
        val viewport = rule.onNodeWithTag("gfvpn_country_360").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "gfvpn-countries-360.png") }
        rule.onNodeWithText("🇷🇺 Россия — серверов: 2").performClick()
        rule.onNodeWithText("Любой сервер группы").assertIsDisplayed()
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "gfvpn-country-selected-360.png") }
        assertEquals("RU", selection.value)
    }
}
