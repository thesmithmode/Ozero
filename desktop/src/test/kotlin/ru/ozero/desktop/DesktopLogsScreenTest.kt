package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

@OptIn(ExperimentalTestApi::class)
class DesktopLogsScreenTest {
    @ParameterizedTest
    @ValueSource(ints = [320, 340, 460])
    fun `severity filters remain reachable in narrow windows`(width: Int) = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(width.dp, 640.dp),
                    entries = listOf(
                        "2026-12-08T10:00:00Z WARN [Desktop] retrying",
                        "2026-12-08T10:01:00Z ERROR [Desktop] failed",
                    ),
                    error = null, actionMessage = null, logLocation = "logs/app.log",
                    onRefresh = {}, onClear = {}, onCopy = {}, onExport = {},
                )
            }
        }
        onNodeWithTag("logs_filter_ERROR").performScrollTo().performClick()
        onNodeWithText("retrying").assertDoesNotExist()
        onNodeWithText("failed").assertIsDisplayed()
        onNodeWithTag("logs_filter_WARN").performScrollTo().performClick()
        onNodeWithText("retrying").assertIsDisplayed()
        onNodeWithText("failed").assertIsDisplayed()
    }

    @Test
    fun `component selection resets after refresh removes it`() = runComposeUiTest {
        var entries by mutableStateOf(
            listOf(
                "2026-12-08T10:00:00Z INFO [WARP] connected",
                "2026-12-08T10:01:00Z ERROR [Desktop] failed",
            ),
        )
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(700.dp, 700.dp), entries = entries,
                    error = null, actionMessage = null, logLocation = "logs/app.log",
                    onRefresh = {}, onClear = {}, onCopy = {}, onExport = {},
                )
            }
        }
        onNode(hasClickAction() and hasText("WARP")).performClick()
        onNodeWithText("connected").assertIsDisplayed()
        onNodeWithText("failed").assertDoesNotExist()
        runOnIdle { entries = listOf("2026-12-08T10:02:00Z WARN [Desktop] restarted") }
        onNodeWithText("restarted").assertIsDisplayed()
    }

    @Test
    fun `menus export severity across components and redact sensitive text`() = runComposeUiTest {
        val copied = mutableListOf<String>()
        val exported = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(700.dp, 700.dp),
                    entries = listOf(
                        "2026-12-08T10:00:00Z INFO [WARP] connected",
                        "2026-12-08T10:01:00Z ERROR [Desktop] token=never-display-this",
                        "2026-12-08T10:02:00Z ERROR [WARP] failed",
                    ),
                    error = null, actionMessage = null, logLocation = "logs/app.log",
                    onRefresh = {}, onClear = {}, onCopy = { copied += it }, onExport = { exported += it },
                )
            }
        }
        onNode(hasClickAction() and hasText("Desktop")).performClick()
        onNodeWithTag("logs_copy_menu").performClick()
        onNodeWithTag("logs_copy_level_ERROR").performClick()
        onNodeWithTag("logs_export_footer").performClick()
        onNodeWithTag("logs_share_level_ERROR").performClick()
        runOnIdle {
            assertEquals(1, copied.size)
            assertTrue(copied.single().contains("failed"))
            assertFalse(copied.single().contains("connected"))
            assertFalse(copied.single().contains("never-display-this"))
            assertEquals(copied.single() + "\n", exported.single())
        }
    }

    @Test
    fun `clear acts immediately even on an empty log`() = runComposeUiTest {
        var clears = 0
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(700.dp, 700.dp), entries = emptyList(),
                    error = null, actionMessage = null, logLocation = "logs/app.log",
                    onRefresh = {}, onClear = { clears++ }, onCopy = {}, onExport = {},
                )
            }
        }
        onNodeWithTag("logs_clear_footer").performClick()
        onNodeWithText("Очистить журнал?").assertDoesNotExist()
        runOnIdle { assertEquals(1, clears) }
    }
}
