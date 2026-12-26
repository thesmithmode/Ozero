package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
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
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.GfVpnServerModes
import ru.ozero.enginescore.settings.GfVpnOptions

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-rRU-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GfVpnModeComparisonTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun serverModesAt360Dp() {
        lateinit var view: View
        val options = mutableStateOf(GfVpnOptions())
        rule.setContent {
            view = LocalView.current
            GfVpnModeComparisonFixture(stringResource(R.string.gfvpn_country)) {
                GfVpnServerModes(options.value, true) { update -> options.value = update(options.value) }
            }
        }
        val viewport = rule.onNodeWithTag("gfvpn_modes_360").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        rule.onNodeWithText("Режим выбора сервера").assertIsDisplayed()
        rule.onNodeWithText("Авто").assertIsSelected()
        rule.onNodeWithText("Выберите режим подбора", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Страна или группа").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "gfvpn-modes-360.png") }
        rule.onNodeWithText("Белый список (Россия)").performClick().assertIsSelected()
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "gfvpn-whitelist-360.png") }
        assertEquals("whitelist-ru", options.value.serverSelection)
    }
}
