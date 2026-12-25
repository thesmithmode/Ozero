package ru.ozero.desktop.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.WarpProfileCardComparisonFixture
import ru.ozero.app.ui.WarpPresetComparisonFixture
import ru.ozero.app.ui.warpPresetComparisonDraft
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class WarpProfileCardComparisonTest {
    @Test
    fun profileCardAt360Dp() = runComposeUiTest {
        val selected = mutableStateOf(true)
        val actions = mutableListOf<String>()
        setContent { WarpProfileCardComparisonFixture(selected, { actions += "edit" }, { actions += "delete" }) }
        val viewport = onNodeWithTag("warp_profile_card_360").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        saveComparisonScreenshot(viewport, "warp-profile-card-360.png")
        onNodeWithTag("warp-card-edit").performClick()
        onNodeWithTag("warp-card-delete").performClick()
        assertEquals(listOf("edit", "delete"), actions)
    }
    @Test
    fun presetCardAt360Dp() = runComposeUiTest {
        val draft = mutableStateOf(warpPresetComparisonDraft())
        setContent { WarpPresetComparisonFixture(draft) }
        val viewport = onNodeWithTag("warp_presets_360").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        saveComparisonScreenshot(viewport, "warp-awg-presets-360.png")
        onNodeWithTag("warp_tweaks_awg_off").performClick()
        assertEquals("0", draft.value.jc)
    }

}
