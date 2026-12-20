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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopBackupScreen
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopBackupScreenTest {
    @Test
    fun `category selection rejects empty export and cancellation preserves the applied set`() = runComposeUiTest {
        val exports = mutableListOf<Set<BackupCategory>>()
        setContent {
            OzeroDesktopTheme {
                DesktopBackupScreen(message = null, busy = false, onExport = { exports.add(it) }, onImport = {})
            }
        }
        onNodeWithTag("backup-categories").performScrollTo().performClick()
        BackupCategory.entries.forEach { onNodeWithTag("backup-${it.name}").performScrollTo().performClick() }
        onNodeWithText("Применить").assertIsNotEnabled()
        onNodeWithTag("backup-BYEDPI").performScrollTo().performClick()
        onNodeWithText("Применить").assertIsEnabled().performClick()
        onNodeWithTag("backup-categories").performScrollTo().performClick()
        onNodeWithTag("backup-CORE").performScrollTo().performClick()
        onNodeWithText("Отмена").performClick()
        onNodeWithText("Экспортировать настройки в зашифрованную копию").performScrollTo().performClick()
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
                        busy = busy,
                        onExport = { actions += "export" },
                        onImport = { actions += "import" },
                    )
                }
            }
        }

        onNodeWithTag("desktop-backup-progress").assertIsDisplayed()
        onNodeWithText("Обработка резервной копии…").assertIsDisplayed().assertIsNotEnabled()
        onNodeWithText("Импортировать настройки из зашифрованной копии").assertIsNotEnabled()
        runOnIdle { assertEquals(emptyList<String>(), actions) }

        busy = false
        message = "Не удалось открыть копию. Проверьте пароль и повторите попытку."
        waitForIdle()

        onNodeWithTag("desktop-backup-progress").assertDoesNotExist()
        onNodeWithText("Не удалось открыть копию. Проверьте пароль и повторите попытку.")
            .assertIsDisplayed()
        onNodeWithText("Экспортировать настройки в зашифрованную копию")
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText("Импортировать настройки из зашифрованной копии")
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText("Заменить текущие настройки?").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()
        runOnIdle { assertEquals(listOf("export"), actions) }
        onNodeWithText("Импортировать настройки из зашифрованной копии").performClick()
        onNodeWithText("Продолжить импорт").performClick()

        runOnIdle { assertEquals(listOf("export", "import"), actions) }
    }

    @Test
    fun `backup screen describes its complete desktop scope and explicit actions`() = runComposeUiTest {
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

        onNodeWithText("Резервная копия настроек ПК").assertExists()
        onNodeWithText(
            "В полную копию входят настройки приложения, профили WARP, sing-box и MASQUE, токен FPTN, " +
                "настройки MasterDNS и ByeDPI, а также группы подписок с URL, профилями и учётными данными. " +
                "Журналы и история сеансов не включаются. Файл целиком, включая токен FPTN и учётные данные, " +
                "шифруется паролем. Восстановить пароль нельзя, " +
                "поэтому храните его отдельно от файла. Импорт заменяет только те категории, " +
                "которые включены в файл.",
        ).assertExists()
        onNodeWithText("Экспортировать настройки в зашифрованную копию")
            .performScrollTo()
            .performClick()
        onNodeWithText("Импортировать настройки из зашифрованной копии")
            .performScrollTo()
            .performClick()
        onNodeWithText("Заменить текущие настройки?").assertExists()
        onNodeWithText("Отмена").performClick()

        assertEquals(1, exports)
        assertEquals(0, imports)
    }
}
