package ru.ozero.desktop.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.WarpControlsComparisonFixture
import ru.ozero.app.ui.settings.engines.WarpMasqueChoice
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class WarpSharedUiScreenshotTest {
    @Test
    fun sharedWarpMasqueControlsAt360Dp() = runComposeUiTest {
        val selected = mutableStateOf(WarpMasqueChoice.WARP)
        var generated = 0
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                WarpControlsComparisonFixture(selected) { generated++ }
            }
        }
        val viewport = onNodeWithTag("warp_shared_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        saveComparisonScreenshot(viewport, "warp-shared-controls-360.png")

        onNodeWithTag("warp_transport_awg").assertIsSelected()
        onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        onNodeWithTag("warp_transport_apply").assertIsDisplayed().assertIsEnabled()
        onNodeWithTag("warp_generate_button").performClick()
        assertEquals(1, generated)
    }
}
