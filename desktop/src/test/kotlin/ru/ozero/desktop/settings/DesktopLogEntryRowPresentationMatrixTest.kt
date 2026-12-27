package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import ru.ozero.desktop.DesktopLogsScreen
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopLogEntryRowPresentationMatrixTest {
    @Test
    fun `screen renders each severity and limits component metadata`() = runComposeUiTest {
        var level by mutableStateOf("INFO")
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(460.dp, 600.dp),
                    entries = listOf("2026-12-06T14:00:00Z $level [component-name-longer-than-limit] diagnostic body"),
                    error = null, actionMessage = null, logLocation = "log",
                    onRefresh = {}, onClear = {}, onCopy = {}, onExport = {},
                )
            }
        }
        listOf("INFO", "WARN", "ERROR").forEach { next ->
            runOnIdle { level = next }
            check(onAllNodesWithText(next).fetchSemanticsNodes().isNotEmpty())
            onNodeWithText("diagnostic body").assertIsDisplayed()
        }
        onNodeWithText("component-na").assertIsDisplayed()
    }
}
