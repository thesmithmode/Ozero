package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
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
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EngineSettingsSharedScreenshotTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun sharedEngineSettingsAt360Dp() {
        lateinit var view: View
        val gf = mutableStateOf("auto")
        val ur = mutableStateOf("auto")
        val fixed = mutableStateOf(false)
        val direct = mutableStateOf(false)
        val region = mutableStateOf(false)
        rule.setContent {
            view = LocalView.current
            EngineSettingsComparisonFixture(gf, ur, fixed, direct, region)
        }
        val viewport = rule.onNodeWithTag("engine_settings_360").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "engine-settings-shared-360.png") }
        rule.onNodeWithTag("gf-mode-whitelist-ru").performClick().assertIsSelected()
        rule.onNodeWithTag("ur-mode-quality").performClick().assertIsSelected()
        rule.onNodeWithTag("urnetwork_toggle_fixed_ip").performClick().assertIsOn()
        rule.onNodeWithTag("ur-region").performClick().assertIsSelected()
    }
    @Test
    fun sharedUrnetworkBalanceAt360Dp() {
        lateinit var view: View
        rule.setContent {
            view = LocalView.current
            UrnetworkBalanceComparisonFixture()
        }
        val viewport = rule.onNodeWithTag("urnetwork_balance_360").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "urnetwork-balance-shared-360.png") }
    }

}
