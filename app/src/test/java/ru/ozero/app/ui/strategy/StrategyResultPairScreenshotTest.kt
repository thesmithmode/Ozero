package ru.ozero.app.ui.strategy

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.saveComparisonScreenshot
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-rRU-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StrategyResultPairScreenshotTest : StrategyScreenFixture() {
    @Test
    fun completedResultAt360Dp() {
        lateinit var view: View
        results.value = listOf(
            StrategyResult(
                command = "-s1", successCount = 1, totalRequests = 1, currentProgress = 1,
                isCompleted = true, avgDurationMs = 24, lastSite = "example.com",
            ),
        )
        bindModel()
        compose.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 640.dp).testTag("strategy-pair-viewport")) {
                    StrategyTestScreen(onBack = {}, viewModel = model)
                }
            }
        }
        val viewport = compose.onNodeWithTag("strategy-pair-viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        compose.onNodeWithTag("strategy_test_screen").assertIsDisplayed()
        compose.onNodeWithTag("saved_strategies_btn").assertIsDisplayed()
        compose.onNodeWithTag("strategy_item_0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("1/1 · avg 24 ms · example.com").assertIsDisplayed()
        compose.onNodeWithTag("strategy_save_0").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Результаты по сайтам").assertDoesNotExist()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "byedpi-strategy-result-360.png") }
    }
}
