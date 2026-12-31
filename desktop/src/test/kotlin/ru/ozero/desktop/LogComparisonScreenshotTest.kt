package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.logs.checkRouteFilter
import ru.ozero.app.ui.logs.checkRouteFilterReset
import ru.ozero.app.ui.logs.comparisonRouteEvents
import ru.ozero.app.ui.logs.logComparisonInput
import ru.ozero.desktop.settings.DesktopLogFilter
import ru.ozero.enginescore.RouteLogEvent

@OptIn(ExperimentalTestApi::class)
class LogComparisonScreenshotTest {
    @Test
    fun sharedLogsAt360Dp() = runComposeUiTest {
        val entries = listOf(
            "1970-01-01T00:00:00Z INFO [Desktop] comparison info",
            "1970-01-01T00:00:01Z ERROR [Desktop] $logComparisonInput",
        )
        val safe = checkNotNull(DesktopLogFilter.parse(entries.last())).message
        assertFalse(safe.contains("secret"))
        assertTrue(safe.contains("<redacted-uri>"))
        var visibleEntries by mutableStateOf(entries)
        val routes = MutableStateFlow(emptyList<RouteLogEvent>())
        var backs = 0
        var cleared = 0
        var copied = ""
        var exported = ""
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                DesktopLogsScreen(
                    modifier = Modifier.size(360.dp, 500.dp).testTag("logs_comparison_viewport"),
                    routeEventFlow = routes,
                    entries = visibleEntries, error = null, actionMessage = null, logLocation = "logs/app.log",
                    onRefresh = {}, onClear = {
                        cleared++
                        visibleEntries = emptyList()
                    },
                    onCopy = { copied = it }, onExport = { exported = it }, onBack = { backs++ },
                )
            }
        }
        val viewport = onNodeWithTag("logs_comparison_viewport").assertIsDisplayed()
        val bounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        assertEquals(500.dp, bounds.bottom - bounds.top)
        val message = onNodeWithText(safe).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(message.left >= bounds.left && message.right <= bounds.right)
        assertTrue(message.bottom - message.top > 0.dp && message.bottom - message.top <= 40.dp)
        val layouts = mutableListOf<TextLayoutResult>()
        onNodeWithText(safe).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(FontFamily(Font("fonts/DroidSansMono.ttf")), layouts.single().layoutInput.style.fontFamily)
        saveComparisonScreenshot(viewport, "logs-shared-360.png")
        routes.value = comparisonRouteEvents
        checkRouteFilter()
        saveComparisonScreenshot(viewport, "logs-route-360.png")
        routes.value = emptyList()
        checkRouteFilterReset()
        onNodeWithText("Копировать").performClick()
        onNodeWithText("+ warn, error").assertIsDisplayed()
        onNodeWithTag("logs_copy_level_WARN").performClick()
        runOnIdle {
            assertTrue(copied.contains("diagnostic message"))
            assertFalse(copied.contains("comparison info"))
            assertFalse(copied.contains("secret"))
        }
        onNodeWithContentDescription("Поделиться").performClick()
        onNodeWithText("+ warn, error").assertIsDisplayed()
        onNodeWithTag("logs_share_level_ERROR").performClick()
        runOnIdle { assertTrue(exported.contains("<redacted-uri>")) }
        onNodeWithText("logs/app.log").assertDoesNotExist()
        onNode(hasClickAction() and hasText("ERROR")).assertIsDisplayed().performClick()
        onNodeWithText("comparison info").assertDoesNotExist()
        onNodeWithText(safe).assertIsDisplayed()
        onNodeWithText("Очистить").performClick()
        onNodeWithText("Очистить журнал?").assertDoesNotExist()
        onNodeWithText(safe).assertDoesNotExist()
        onNodeWithContentDescription("Назад").performClick()
        runOnIdle {
            assertEquals(1, backs)
            assertEquals(1, cleared)
        }
    }
}
