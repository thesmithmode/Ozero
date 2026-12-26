package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.logs.LogComparisonFixture
import ru.ozero.app.ui.logs.logComparisonInput
import ru.ozero.desktop.settings.DesktopLogFilter

@OptIn(ExperimentalTestApi::class)
class LogComparisonScreenshotTest {
    @Test
    fun sharedLogsAt360Dp() = runComposeUiTest {
        val safe = checkNotNull(DesktopLogFilter.parse("2026-12-08T10:00:00Z ERROR [Desktop] $logComparisonInput"))
            .message
        assertFalse(safe.contains("secret"))
        assertTrue(safe.contains("<redacted-uri>"))
        setContent { OzeroDesktopTheme { LogComparisonFixture(safe) } }
        val viewport = onNodeWithTag("logs_comparison_viewport").assertIsDisplayed()
        val bounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        val message = onNodeWithTag("comparison_log_message").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(message.left >= bounds.left && message.right <= bounds.right)
        assertTrue(message.bottom - message.top > 60.dp)
        onNodeWithText(safe).assertIsDisplayed()
        saveComparisonScreenshot(viewport, "logs-shared-360.png")
        onNodeWithTag("comparison_log_error").performClick()
        onNodeWithTag("comparison_log_export").assertIsDisplayed()
        onNodeWithTag("comparison_log_clear").assertIsDisplayed()
    }
}
