package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class DesktopLogsScreenTest {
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

            onNodeWithText("Информация").assertExists()
            onNodeWithText("Предупреждение").assertExists()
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
