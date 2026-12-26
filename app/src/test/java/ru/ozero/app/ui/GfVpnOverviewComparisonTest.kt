package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
class GfVpnOverviewComparisonTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun overviewAt360Dp() {
        lateinit var view: View
        val options = mutableStateOf(GfVpnOptions())
        var splitOpened = 0
        rule.setContent {
            view = LocalView.current
            GfVpnOverviewComparisonFixture(
                stringResource(R.string.gfvpn_summary),
                stringResource(R.string.gfvpn_installed),
                stringResource(R.string.settings_split_tunnel_title),
                { splitOpened++ },
            ) { GfVpnServerModes(options.value, true) { update -> options.value = update(options.value) } }
        }
        val viewport = rule.onNodeWithTag("gfvpn_overview_360").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "gfvpn-overview-360.png") }
        rule.onNodeWithText("Авто").assertIsSelected()
        rule.onNodeWithText("Раздельное туннелирование").performClick()
        assertEquals(1, splitOpened)
    }
}
