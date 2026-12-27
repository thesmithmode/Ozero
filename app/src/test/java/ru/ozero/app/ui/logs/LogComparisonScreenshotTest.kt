package ru.ozero.app.ui.logs

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import ru.ozero.app.logging.LogEntry
import ru.ozero.app.logging.LogLevel
import ru.ozero.app.ui.saveComparisonScreenshot
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.LogSanitizer
import ru.ozero.enginescore.RouteLogEvent

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LogComparisonScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var view: View

    @Test
    fun sharedLogsAt360Dp() {
        val safe = LogSanitizer.sanitize(logComparisonInput)
        assertFalse(safe.contains("secret"))
        assertTrue(safe.contains("<redacted-uri>"))
        val entries = listOf(
            LogEntry(0L, LogLevel.INFO, "Desktop", 1, "comparison info"),
            LogEntry(1000L, LogLevel.ERROR, "Desktop", 1, safe),
        )
        var state by mutableStateOf(LogsUiState(entries = entries))
        var routes by mutableStateOf(emptyList<RouteLogEvent>())
        var backs = 0
        var clears = 0
        compose.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 500.dp).testTag("logs_comparison_viewport")) {
                    LogsScreenContent(
                        state = state.withRouteEvents(routes),
                        onBack = { backs++ },
                        onClear = {
                            clears++
                            state = state.copy(entries = emptyList())
                        },
                        onCopyAll = { "" },
                        onCopyFiltered = { "" },
                        onCreateFilteredFile = { _, reply -> reply(null) },
                        onTagFilter = { state = state.copy(tagFilter = it) },
                        onLevelFilter = { state = state.copy(levelFilter = it) },
                    )
                }
            }
        }
        val viewport = compose.onNodeWithTag("logs_comparison_viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(500.dp, size.bottom - size.top)
        val message = compose.onNodeWithText(safe).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(message.left >= size.left && message.right <= size.right)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "logs-shared-360.png") }
        routes = comparisonRouteEvents
        compose.checkRouteFilter()
        compose.runOnIdle { saveComparisonScreenshot(view, bounds, "logs-route-360.png") }
        routes = emptyList()
        compose.checkRouteFilterReset()
        compose.onNodeWithTag(LogsScreenTestTags.filterChip("ERROR")).performScrollTo().performClick()
        compose.onNodeWithText("comparison info").assertDoesNotExist()
        compose.onNodeWithText(safe).assertIsDisplayed()
        compose.onNodeWithTag(LogsScreenTestTags.CLEAR_FOOTER).performClick()
        compose.onNodeWithText(safe).assertDoesNotExist()
        compose.onNodeWithTag(LogsScreenTestTags.BACK).performClick()
        compose.runOnIdle {
            assertEquals(1, clears)
            assertEquals(1, backs)
        }
    }
}
