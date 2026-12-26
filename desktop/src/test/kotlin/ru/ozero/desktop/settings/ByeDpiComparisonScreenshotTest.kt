package ru.ozero.desktop.settings

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.ByeDpiComparisonFixture
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class ByeDpiComparisonScreenshotTest {
    @Test
    fun bothModesAt360Dp() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                ByeDpiComparisonFixture(
                    desktopString("byedpi_mode_title"),
                    desktopString("byedpi_mode_segment_ui"),
                    desktopString("byedpi_mode_segment_cmd"),
                ) { desktopByeDpiUiLabels(it) }
            }
        }
        val viewport = onNodeWithTag("byedpi_comparison_viewport").assertIsDisplayed()
        val bounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        onNodeWithTag("byedpi_mode_ui_segment").assertIsSelected()
        saveComparisonScreenshot(viewport, "byedpi-simple-360.png")
        onNodeWithTag("byedpi_mode_cmd_segment").performClick().assertIsSelected()
        saveComparisonScreenshot(viewport, "byedpi-command-360.png")
    }
}
