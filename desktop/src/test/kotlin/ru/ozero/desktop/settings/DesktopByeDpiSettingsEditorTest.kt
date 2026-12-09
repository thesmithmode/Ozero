package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelectable
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopByeDpiSettingsEditorTest {
    @Test
    fun `simple and command line modes keep saved args intact`() = runComposeUiTest {
        val original = DesktopByeDpiSettings(args = "-Kt,h -o1")
        var saved: DesktopByeDpiSettings? = null
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 600.dp)) {
                    DesktopByeDpiSettingsEditor(
                        settings = original,
                        error = null,
                        enabled = true,
                        onSave = { saved = it },
                    )
                }
            }
        }

        val commandLine = onNode(hasText("Командная строка") and isSelectable())
        val simple = onNode(hasText("Простой") and isSelectable())
        val argsField = onNode(hasSetTextAction() and hasText("Параметры", substring = false))
        commandLine.assertIsSelected()
        argsField.performTextReplacement("-Kt,h -o2")
        simple.performClick().assertIsSelected()

        onNode(hasText("Сохранить параметры")).performClick()
        assertEquals(original.args, saved?.args)

        commandLine.performClick().assertIsSelected()
        onNode(hasText("-Kt,h -o2", substring = false)).assertIsDisplayed()
    }

    @Test
    fun `hosts filter labels form accessible selectable options`() = runComposeUiTest {
        var saved: DesktopByeDpiSettings? = null
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 600.dp)) {
                    DesktopByeDpiSettingsEditor(
                        settings = DesktopByeDpiSettings(),
                        error = null,
                        enabled = true,
                        onSave = { saved = it },
                    )
                }
            }
        }

        val disabledOption = onNode(hasText("Выключен") and isSelectable())
        val blacklistOption = onNode(hasText("Исключить указанные домены") and isSelectable())
        disabledOption.assertIsSelectable().assertIsSelected()
        blacklistOption.performClick().assertIsSelected()
        disabledOption.assertIsNotSelected()

        onNode(hasText("Сохранить параметры")).performClick()
        assertEquals(DesktopByeDpiHostsMode.BLACKLIST, saved?.hostsMode)
    }
}
