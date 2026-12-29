package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopBackupPreview
import ru.ozero.desktop.DesktopBackupScreen
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopBackupScreenTest {
    @Test
    fun `both primary actions remain visible and usable in a narrow window`() = runComposeUiTest {
        var exports = 0
        var imports = 0
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(360.dp, 260.dp)) {
                    DesktopBackupScreen(
                        message = null,
                        busy = false,
                        onExport = { exports++ },
                        onImport = { imports++ },
                    )
                }
            }
        }
        listOf("Экспортировать настройки", "Импортировать настройки").forEach { title ->
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithText(title, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertEquals(1, layout.lineCount, title)
            val lineWidth = layout.getLineRight(0) - layout.getLineLeft(0)
            org.junit.jupiter.api.Assertions.assertTrue(
                lineWidth <= layout.size.width + 1f &&
                    layout.getLineLeft(0) >= -1f &&
                    layout.getLineRight(0) <= layout.size.width + 1f,
                "$title line width: $lineWidth, available: ${layout.size.width}",
            )
            assertFalse(
                layout.didOverflowHeight,
                "$title height: ${layout.size.height}, paragraph: ${layout.multiParagraph.height}",
            )
            repeat(layout.lineCount) { line ->
                assertFalse(layout.isLineEllipsized(line), "$title was ellipsized")
            }
        }
        onNodeWithText("Экспортировать настройки").performScrollTo().performClick()
        runOnIdle { assertEquals(0, exports) }
        onNodeWithText("Продолжить").performClick()
        onNodeWithText("Импортировать настройки").performScrollTo().performClick()
        onNodeWithText("Что восстановить?").assertDoesNotExist()
        runOnIdle {
            assertEquals(1, exports)
            assertEquals(1, imports)
        }
    }

    @Test
    fun `restore selection is independent of export and an empty restore cannot proceed`() = runComposeUiTest {
        var imported: Set<BackupCategory>? = null
        setContent {
            OzeroDesktopTheme {
                DesktopBackupScreen(message = null, busy = false, onExport = {}, onImport = { publish ->
                    publish(DesktopBackupPreview(BackupCategory.standard) { imported = it })
                })
            }
        }
        onNodeWithText("Экспортировать настройки").performClick()
        onNodeWithTag("backup_category_MASQUE").performClick()
        onNodeWithText("Продолжить").performClick()
        onNodeWithText("Импортировать настройки").performScrollTo().performClick()
        BackupCategory.standard.forEach { onNodeWithTag("backup_category_${it.name}").performClick() }
        onNodeWithText("Продолжить").assertIsNotEnabled()
        onNodeWithTag("backup_category_MASQUE").performClick()
        onNodeWithText("Продолжить").performClick()
        assertEquals(setOf(BackupCategory.MASQUE), imported)
    }

    @Test
    fun `operation result stays visible when content is scrolled in a compact window`() = runComposeUiTest {
        var message by mutableStateOf<String?>(null)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(360.dp, 260.dp)) {
                    DesktopBackupScreen(
                        message = message,
                        onMessageDismissed = { message = null },
                        busy = false,
                        onExport = {},
                        onImport = {},
                    )
                }
            }
        }
        onNodeWithText("Импортировать настройки").performScrollTo()
        mainClock.autoAdvance = false
        runOnIdle { message = "Не удалось восстановить копию." }
        mainClock.advanceTimeBy(300)
        onNodeWithText("Не удалось восстановить копию.").assertIsDisplayed()
        onNodeWithText("Импортировать настройки").assertIsNotEnabled()
        mainClock.advanceTimeBy(6000)
        mainClock.autoAdvance = true
        waitForIdle()
        onNodeWithText("Импортировать настройки").performScrollTo().performClick()
        onNodeWithText("Что восстановить?").assertDoesNotExist()
    }

    @Test
    fun `private gfVPN sources require a separate explicit choice in both operations`() = runComposeUiTest {
        var exported: Set<BackupCategory>? = null
        var imported: Set<BackupCategory>? = null
        setContent {
            OzeroDesktopTheme {
                DesktopBackupScreen(message = null, busy = false, onExport = { exported = it }, onImport = {
                    it(DesktopBackupPreview(BackupCategory.entries.toSet()) { choice -> imported = choice })
                })
            }
        }
        onNodeWithText("Экспортировать настройки").performScrollTo().performClick()
        onNodeWithText("Продолжить").performClick()
        runOnIdle { assertEquals(BackupCategory.standard, exported) }
        onNodeWithText("Экспортировать настройки").performScrollTo().performClick()
        onNodeWithTag("backup_category_GFVPN").performScrollTo().assertIsOff().performClick()
        onNodeWithText("Продолжить").performClick()
        runOnIdle { assertEquals(BackupCategory.entries.toSet(), exported) }
        onNodeWithText("Импортировать настройки").performScrollTo().performClick()
        onNodeWithTag("backup_category_GFVPN").performScrollTo().assertIsOff().performClick()
        onNodeWithText("Продолжить").performClick()
        runOnIdle { assertEquals(BackupCategory.entries.toSet(), imported) }
    }

    @Test
    fun `category selection rejects empty export and cancellation preserves the applied set`() = runComposeUiTest {
        val exports = mutableListOf<Set<BackupCategory>>()
        setContent {
            OzeroDesktopTheme {
                DesktopBackupScreen(message = null, busy = false, onExport = { exports.add(it) }, onImport = {})
            }
        }
        onNodeWithText("Экспортировать настройки").performScrollTo().performClick()
        BackupCategory.standard.forEach { onNodeWithTag("backup_category_${it.name}").performScrollTo().performClick() }
        onNodeWithText("Продолжить").assertIsNotEnabled()
        onNodeWithTag("backup_category_BYEDPI").performScrollTo().performClick().assertIsOn()
        onNodeWithText("Продолжить").assertIsEnabled().performClick()
        onNodeWithText("Экспортировать настройки").performScrollTo().performClick()
        onNodeWithTag("backup_category_CORE").performScrollTo().performClick()
        onNodeWithText("Отмена").performClick()
        onNodeWithText("Экспортировать настройки").performScrollTo().performClick()
        onNodeWithTag("backup_category_CORE").assertIsOff()
        onNodeWithTag("backup_category_BYEDPI").assertIsOn()
        runOnIdle { assertEquals(listOf(setOf(BackupCategory.BYEDPI)), exports) }
    }

    @Test
    fun `busy backup actions unlock after a failed operation for retry`() = runComposeUiTest {
        var busy by mutableStateOf(true)
        var message by mutableStateOf<String?>(null)
        val actions = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 1000.dp)) {
                    DesktopBackupScreen(
                        message = message,
                        onMessageDismissed = { message = null },
                        busy = busy,
                        onExport = { actions += "export" },
                        onImport = { publish ->
                            publish(DesktopBackupPreview(BackupCategory.standard) { actions += "import" })
                        },
                    )
                }
            }
        }

        onNodeWithTag("backup-progress").assertIsDisplayed()
        onNodeWithText("Обработка резервной копии…").assertDoesNotExist()
        onNodeWithText("Импортировать настройки").assertDoesNotExist()
        runOnIdle { assertEquals(emptyList<String>(), actions) }

        mainClock.autoAdvance = false
        busy = false
        message = "Не удалось открыть копию. Проверьте пароль и повторите попытку."
        mainClock.advanceTimeBy(300)
        waitForIdle()

        onNodeWithTag("backup-progress").assertDoesNotExist()
        onNodeWithText("Не удалось открыть копию. Проверьте пароль и повторите попытку.")
            .assertIsDisplayed()
        onNodeWithText("Импортировать настройки").assertIsNotEnabled()
        mainClock.advanceTimeBy(6000)
        mainClock.autoAdvance = true
        waitForIdle()
        onNodeWithText("Экспортировать настройки")
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText("Продолжить").performClick()
        onNodeWithText("Импортировать настройки")
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText("Что восстановить?").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()
        runOnIdle { assertEquals(listOf("export"), actions) }
        onNodeWithText("Импортировать настройки").performClick()
        onNodeWithText("Продолжить").performClick()

        runOnIdle { assertEquals(listOf("export", "import"), actions) }
    }

    @Test
    fun `backup screen uses shared warning and explicit actions`() = runComposeUiTest {
        var exports = 0
        var imports = 0

        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 700.dp)) {
                    DesktopBackupScreen(
                        message = null,
                        busy = false,
                        onExport = { exports++ },
                        onImport = { imports++ },
                    )
                }
            }
        }

        onNodeWithText("Экспорт / Импорт").assertExists()
        onNodeWithText("Файл резервной копии содержит чувствительные данные", substring = true).assertExists()
        onNodeWithText("Восстановить пароль нельзя", substring = true).assertDoesNotExist()
        onNodeWithText("Журналы и история сеансов не сохраняются", substring = true).assertDoesNotExist()
        onNodeWithText("Импорт заменяет только выбранные категории", substring = true).assertDoesNotExist()
        onNodeWithText("Экспортировать настройки").performScrollTo().performClick()
        onNodeWithText("Что бэкапить?").assertIsDisplayed()
        onNodeWithTag("backup-categories").assertDoesNotExist()
        onNodeWithText("Отмена").performClick()
        onNodeWithText("Импортировать настройки").performClick()
        onNodeWithText("Что восстановить?").assertDoesNotExist()
        assertEquals(0, exports)
        assertEquals(1, imports)
    }
}
