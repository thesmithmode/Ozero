package ru.ozero.desktop

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
internal class DesktopByeDpiStrategyRouteTest : OzeroDesktopAppNavigationTestFixture() {
    @Test
    fun `strategy back returns to ByeDPI with one back control`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        withApp {
            clickDock("Настройки")
            clickText("ByeDPI args")
            onNodeWithTag("byedpi_open_strategy_test_btn").assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()

            onNodeWithTag("strategy_test_screen").assertIsDisplayed()
            onNodeWithTag("scan_mode_fast").performClick()
            onNodeWithTag("strategy_settings_btn").performClick()
            settle()
            onNodeWithTag("strategy_settings_sheet").performSemanticsAction(SemanticsActions.Dismiss)
            settle()
            onAllNodesWithContentDescription("Назад").assertCountEquals(1)
            onNodeWithContentDescription("Назад").performClick()
            settle()
            onNodeWithTag("byedpi_settings").assertIsDisplayed()
            onNodeWithTag("byedpi_back").assertIsDisplayed()
            onNodeWithTag("byedpi_open_strategy_test_btn").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithTag("scan_mode_fast").assertIsSelected()
        }
    }
}
