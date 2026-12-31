package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiSiteResult
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyCandidate
import ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyResult
import ru.ozero.desktop.settings.DesktopStrings

@OptIn(ExperimentalTestApi::class)
class StrategyResultPairScreenshotTest {
    @Test
    fun completedResultAt360Dp() = runComposeUiTest {
        val result = DesktopByeDpiStrategyResult(
            DesktopByeDpiStrategyCandidate("-s1", "-s1"),
            listOf(DesktopByeDpiSiteResult("example.com", 24, 206)),
        )
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp).testTag("strategy-pair-viewport")) {
                    DesktopByeDpiStrategyScreen(
                        options = fastStrategyOptions(),
                        modifier = Modifier,
                        state = DesktopByeDpiStrategyState(results = listOf(result)),
                        canStart = true,
                        canApply = true,
                        onBack = {},
                        onStart = {},
                        onStop = {},
                        onApply = {},
                    )
                }
            }
        }
        val viewport = onNodeWithTag("strategy-pair-viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        onNodeWithTag("strategy_test_screen").assertIsDisplayed()
        onNodeWithTag("saved_strategies_btn").assertIsDisplayed()
        onNodeWithTag("strategy_item_0").performScrollTo().assertIsDisplayed()
        onNodeWithText("1/1 · avg 24 ms · example.com").assertIsDisplayed()
        onNodeWithTag("strategy_save_0").assertIsDisplayed().assertIsEnabled()
        onNodeWithText(DesktopStrings.get("desktop_bye_strategy_details", "ru")).assertDoesNotExist()
        saveComparisonScreenshot(viewport, "byedpi-strategy-result-360.png")
    }
}
