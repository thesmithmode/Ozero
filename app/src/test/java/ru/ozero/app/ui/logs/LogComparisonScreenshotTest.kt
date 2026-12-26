package ru.ozero.app.ui.logs

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.saveComparisonScreenshot
import ru.ozero.enginescore.LogSanitizer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LogComparisonScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var view: View

    @Test
    fun sharedLogsAt360Dp() {
        val safe = LogSanitizer.sanitize(logComparisonInput)
        assertFalse(safe.contains("secret"))
        assertTrue(safe.contains("<redacted-uri>"))
        compose.setContent {
            view = LocalView.current
            LogComparisonFixture(safe)
        }
        val viewport = compose.onNodeWithTag("logs_comparison_viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        val message = compose.onNodeWithTag("comparison_log_message").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(message.left >= size.left && message.right <= size.right)
        compose.onNodeWithText(safe).assertIsDisplayed()
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "logs-shared-360.png") }
        compose.onNodeWithTag("comparison_log_error").performClick()
        compose.onNodeWithTag("comparison_log_export").assertIsDisplayed()
        compose.onNodeWithTag("comparison_log_clear").assertIsDisplayed()
    }
}
