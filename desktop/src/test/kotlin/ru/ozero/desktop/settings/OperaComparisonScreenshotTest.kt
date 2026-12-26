package ru.ozero.desktop.settings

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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.OperaComparisonFixture
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class OperaComparisonScreenshotTest {
    @Test
    fun operaChoicesAt360Dp() = runComposeUiTest {
        setContent { OzeroDesktopTheme { OperaComparisonFixture() } }
        val viewport = onNodeWithTag("opera_comparison_viewport").assertIsDisplayed()
        val bounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        saveComparisonScreenshot(viewport, "opera-shared-360.png")
        listOf("Europe", "Asia", "Americas").forEach { label ->
            val chip = onNodeWithText(label).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(chip.left >= bounds.left && chip.right <= bounds.right)
        }
        onNodeWithText("Asia").performClick().assertIsSelected()
        onNodeWithText("Random").performClick().assertIsSelected()
    }
}
