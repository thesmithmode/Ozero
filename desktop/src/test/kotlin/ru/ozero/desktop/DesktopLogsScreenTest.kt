package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class DesktopLogsScreenTest {
    @Test
    fun `all severity filters remain reachable without scrolling on a narrow window`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(340.dp, 640.dp),
                    entries = listOf(
                        "2026-12-08T10:00:00Z WARN [Desktop] retrying",
                        "2026-12-08T10:01:00Z ERROR [Desktop] failed",
                    ),
                    error = null,
                    actionMessage = null,
                    logLocation = "logs/app.log",
                    onRefresh = {},
                    onClear = {},
                    onCopy = {},
                    onExport = {},
                )
            }
        }

        val warning = onNode(hasClickAction() and hasText("Предупреждение")).assertIsDisplayed()
        val error = onNode(hasClickAction() and hasText("Ошибка")).assertIsDisplayed()
        assertTrue(error.fetchSemanticsNode().boundsInRoot.top >= warning.fetchSemanticsNode().boundsInRoot.bottom)
        error.performClick()
        onNodeWithText("1 / 2").assertIsDisplayed()
        onNodeWithText("failed").assertIsDisplayed()
        onNodeWithText("retrying").assertDoesNotExist()
    }

    @Test
    fun `component filter resets when refreshed entries no longer contain that component`() = runComposeUiTest {
        var entries by mutableStateOf(
            listOf(
                "2026-12-08T10:00:00Z INFO [WARP] connected",
                "2026-12-08T10:01:00Z ERROR [Desktop] failed",
            ),
        )
        setContent {
            Box(Modifier.size(700.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopLogsScreen(
                        entries = entries,
                        error = null,
                        actionMessage = null,
                        logLocation = "logs/app.log",
                        onRefresh = {},
                        onClear = {},
                        onCopy = {},
                        onExport = {},
                    )
                }
            }
        }

        onNode(hasText("WARP") and hasClickAction())
            .performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText("1 / 2").assertIsDisplayed()

        entries = listOf("2026-12-08T10:02:00Z WARN [Desktop] restarted")

        waitForIdle()
        onNodeWithText("1 / 1").assertIsDisplayed()
        onNodeWithText("restarted").assertIsDisplayed()
        onAllNodesWithText("Нет событий для выбранных фильтров.").assertCountEquals(0)
    }

    @Test
    fun `level filters show Russian labels while selection and exported lines stay unchanged`() =
        runComposeUiTest {
            val exported = mutableListOf<String>()
            val source = "2026-12-08T10:01:00Z ERROR [Desktop] failed"
            setContent {
                Box(Modifier.size(700.dp, 700.dp)) {
                    OzeroDesktopTheme {
                        DesktopLogsScreen(
                            entries = listOf("2026-12-08T10:00:00Z INFO [WARP] connected", source),
                            error = null,
                            actionMessage = null,
                            logLocation = "logs/app.log",
                            onRefresh = {},
                            onClear = {},
                            onCopy = {},
                            onExport = { exported += it },
                        )
                    }
                }
            }

            onNode(hasClickAction() and hasText("Информация")).assertExists()
            onNode(hasClickAction() and hasText("Предупреждение")).assertExists()
            onNode(hasClickAction() and hasText("Ошибка")).performClick()
            onNodeWithText("Экспорт .log").performClick()

            assertEquals("$source\n", exported.single())
        }

    @Test
    fun `bottom export actions pass only visible filtered entries to callbacks`() = runComposeUiTest {
        val copied = mutableListOf<String>()
        val exported = mutableListOf<String>()
        val entries = listOf(
            "2026-12-08T10:00:00Z INFO [WARP] connected",
            "2026-12-08T10:01:00Z ERROR [Desktop] failed",
        )
        setContent {
            Box(Modifier.size(700.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopLogsScreen(
                        entries = entries,
                        error = null,
                        actionMessage = null,
                        logLocation = "logs/app.log",
                        onRefresh = {},
                        onClear = {},
                        onCopy = { copied += it },
                        onExport = { exported += it },
                    )
                }
            }
        }

        onAllNodesWithText("WARP")[0].performClick()
        onNodeWithText("Копировать").assertIsDisplayed().performClick()
        onNodeWithText("Экспорт .log").assertIsDisplayed().performClick()

        assertEquals(1, copied.size)
        assertEquals(1, exported.size)
        assertTrue(copied.single().contains("[WARP] connected"))
        assertFalse(copied.single().contains("[Desktop] failed"))
        assertTrue(exported.single().contains("[WARP] connected"))
        assertFalse(exported.single().contains("[Desktop] failed"))
    }

    @Test
    fun `clear requires confirmation and can be canceled`() = runComposeUiTest {
        var clearCount = 0
        setContent {
            Box(Modifier.size(360.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopLogsScreen(
                        entries = listOf("2026-12-08T10:00:00Z INFO [WARP] connected"),
                        error = null,
                        actionMessage = null,
                        logLocation = "logs/app.log",
                        onRefresh = {},
                        onClear = { clearCount++ },
                        onCopy = {},
                        onExport = {},
                    )
                }
            }
        }

        onNodeWithText("Очистить").performClick()
        onNodeWithText("Очистить журнал?").assertExists()
        assertEquals(0, clearCount)
        onNodeWithText("Отмена").performClick()
        assertEquals(0, clearCount)
        onNodeWithText("Очистить").performClick()
        onNodeWithText("Очистить журнал?").assertExists()
        onNodeWithText("Очистить журнал").performClick()
        assertEquals(1, clearCount)
    }

    @Test
    fun `empty logs keep action controls disabled`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(360.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopLogsScreen(
                        entries = emptyList(),
                        error = null,
                        actionMessage = null,
                        logLocation = "logs/app.log",
                        onRefresh = {},
                        onClear = {},
                        onCopy = {},
                        onExport = {},
                    )
                }
            }
        }

        onNodeWithText("Копировать").assertIsDisplayed().assertIsNotEnabled()
        onNodeWithText("Экспорт .log").assertIsDisplayed().assertIsNotEnabled()
        onNodeWithText("Очистить").assertIsDisplayed().assertIsNotEnabled()
    }
}
