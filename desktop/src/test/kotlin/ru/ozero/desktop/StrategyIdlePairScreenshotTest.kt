package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class StrategyIdlePairScreenshotTest {
    @Test
    fun idleAt360Dp() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp).testTag("strategy-pair-viewport")) {
                    DesktopByeDpiStrategyScreen(
                        options = fastStrategyOptions(),
                        modifier = Modifier,
                        state = DesktopByeDpiStrategyState(),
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
        saveComparisonScreenshot(viewport, "byedpi-strategy-idle-360.png")
    }
}
