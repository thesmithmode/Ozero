package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.LocalDesktopLanguageTag

@OptIn(ExperimentalTestApi::class)
class DesktopLogsScreenTest {
    @ParameterizedTest
    @ValueSource(ints = [320, 340, 460])
    fun `all severity filters remain reachable without scrolling on a narrow window`(width: Int) = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(width.dp, 640.dp).testTag("logs-panel"),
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

        // The component filter above the severity row has its own “Все” button.
        val all = onAllNodes(hasClickAction() and hasText("Все")).assertCountEquals(2)[1]
        val info = onNode(hasClickAction() and hasText("Информация"))
        val warning = onNode(hasClickAction() and hasText("Предупреждение"))
        val error = onNode(hasClickAction() and hasText("Ошибка"))
        val panel = onNodeWithTag("logs-panel").getUnclippedBoundsInRoot()
        val bounds = listOf(all, info, warning, error).map { button ->
            val rect = button.assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(rect.left >= panel.left && rect.right <= panel.right, "$width dp: $rect outside $panel")
            assertTrue(rect.top >= panel.top && rect.bottom <= panel.bottom, "$width dp: $rect outside $panel")
            rect
        }
        // FlowRow may wrap at different labels depending on the platform font.
        bounds.zipWithNext().forEach { (previous, next) ->
            assertTrue(
                next.top >= previous.bottom || (next.top == previous.top && next.left >= previous.right),
                "$width dp: filters out of order or overlapping: $bounds",
            )
        }
        for (lowerThreshold in listOf(info, warning, all)) {
            error.performClick()
            onNodeWithText("1 / 2").assertIsDisplayed()
            lowerThreshold.performClick()
            onNodeWithText("2 / 2").assertIsDisplayed()
            onNodeWithText("retrying").assertIsDisplayed()
            onNodeWithText("failed").assertIsDisplayed()
        }
        error.performClick()
        onNodeWithText("1 / 2").assertIsDisplayed()
        onNodeWithText("failed").assertIsDisplayed()
        onNodeWithText("retrying").assertDoesNotExist()
    }

    @ParameterizedTest
    @CsvSource("ru,320", "de,320", "en,460")
    fun `long log file path does not hide entries or actions in a compact window`(language: String, width: Int) =
        runComposeUiTest {
            val logPath = "/home/private-user/.local/state/ozero/logs/desktop.log"
            val entries = listOf(
                "2026-12-08T10:00:00Z INFO [Desktop] first-log-marker",
                "2026-12-08T10:01:00Z ERROR [Desktop] last-log-marker",
            )
            val copied = mutableListOf<String>()
            var refreshes = 0
            setContent {
                OzeroDesktopTheme {
                    CompositionLocalProvider(LocalDesktopLanguageTag provides language) {
                        DesktopLogsScreen(
                            modifier = Modifier.size(width.dp, 520.dp),
                            entries = entries,
                            error = null,
                            actionMessage = null,
                            logLocation = logPath,
                            onRefresh = { refreshes++ },
                            onClear = {},
                            onCopy = { copied += it },
                            onExport = {},
                        )
                    }
                }
            }

            onNodeWithText("first-log-marker").assertIsDisplayed()
            onNodeWithText("last-log-marker").assertIsDisplayed()
            onNodeWithText("2 / 2").assertIsDisplayed()
            onNodeWithText(DesktopStrings.get("desktop_logs_file", language, logPath)).assertIsDisplayed()
            onNodeWithText(DesktopStrings.get("ip_card_refresh", language)).assertIsDisplayed().performClick()
            onNodeWithText(DesktopStrings.get("desktop_logs_copy_all", language)).assertIsDisplayed().performClick()
            onNodeWithText(DesktopStrings.get("logs_copy", language)).assertIsDisplayed().performClick()
            assertEquals(1, refreshes)
            assertEquals(listOf(entries.joinToString("\n"), entries.joinToString("\n")), copied)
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
        onNodeWithText("Копировать всё").assertIsDisplayed().performClick()
        onNodeWithText("Экспорт .log").assertIsDisplayed().performClick()

        assertEquals(2, copied.size)
        assertEquals(1, exported.size)
        assertTrue(copied[0].contains("[WARP] connected"))
        assertFalse(copied[0].contains("[Desktop] failed"))
        assertTrue(copied[1].contains("[WARP] connected"))
        assertTrue(copied[1].contains("[Desktop] failed"))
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
    fun `clear and export failures remain visible with the log list`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(360.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopLogsScreen(
                        entries = listOf("2026-12-08T10:00:00Z INFO [WARP] connected"),
                        error = "Clear failed",
                        actionMessage = "Export failed",
                        logLocation = "logs/app.log",
                        onRefresh = {},
                        onClear = {},
                        onCopy = {},
                        onExport = {},
                    )
                }
            }
        }
        onNodeWithText("Clear failed").assertExists()
        onNodeWithText("Export failed").assertExists()
        onNodeWithText("connected").assertExists()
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
