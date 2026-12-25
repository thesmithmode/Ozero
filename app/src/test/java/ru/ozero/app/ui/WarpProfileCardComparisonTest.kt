package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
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
class WarpProfileCardComparisonTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun profileCardAt360Dp() {
        lateinit var view: View
        val selected = mutableStateOf(true)
        val actions = mutableListOf<String>()
        rule.setContent {
            view = LocalView.current
            WarpProfileCardComparisonFixture(selected, { actions += "edit" }, { actions += "delete" })
        }
        val viewport = rule.onNodeWithTag("warp_profile_card_360").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "warp-profile-card-360.png") }
        rule.onNodeWithTag("warp-card-edit").performClick()
        rule.onNodeWithTag("warp-card-delete").performClick()
        assertEquals(listOf("edit", "delete"), actions)
    }
    @Test
    fun presetCardAt360Dp() {
        lateinit var view: View
        val draft = mutableStateOf(warpPresetComparisonDraft())
        rule.setContent {
            view = LocalView.current
            WarpPresetComparisonFixture(draft)
        }
        val viewport = rule.onNodeWithTag("warp_presets_360").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "warp-awg-presets-360.png") }
        rule.onNodeWithTag("warp_tweaks_awg_off").performClick()
        assertEquals("0", draft.value.jc)
    }

}
