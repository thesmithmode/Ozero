package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelectable
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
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
                Column(Modifier.size(900.dp, 600.dp).verticalScroll(rememberScrollState())) {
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
        val argsField = onNode(hasSetTextAction() and hasText("ByeDPI args", substring = false))
        val simpleBounds = onNodeWithTag("byedpi_mode_ui_segment").fetchSemanticsNode().boundsInRoot
        val commandBounds = onNodeWithTag("byedpi_mode_cmd_segment").fetchSemanticsNode().boundsInRoot
        assertEquals(simpleBounds.top, commandBounds.top, 0.1f)
        assertEquals(simpleBounds.width, commandBounds.width, 1f)
        commandLine.assertIsSelected()
        argsField.performSemanticsAction(SemanticsActions.SetText) { action ->
            action(AnnotatedString("-Kt,h -o2"))
        }
        simple.performClick().assertIsSelected()
        onNodeWithTag("byedpi_ui_max_connections").performScrollTo().performTextReplacement("256")
        onNode(hasText("Сохранить параметры")).performScrollTo().assertIsEnabled()
        onNode(hasText("Исключить указанные домены") and isSelectable()).performScrollTo().performClick()

        onNode(hasText("Сохранить параметры")).performScrollTo().performClick()
        assertEquals("-Kt,h -o2", saved?.args)
        assertEquals(true, saved?.useUiMode)
        assertEquals(256, saved?.uiSettings?.maxConnections)
        assertEquals(true, saved?.effectiveArgs()?.contains("-c256"))

        commandLine.performScrollTo().performClick().assertIsSelected()
        onNode(hasSetTextAction() and hasText("-Kt,h -o2")).assertExists()
    }

    @Test
    fun `hosts filter labels form accessible selectable options`() = runComposeUiTest {
        var saved: DesktopByeDpiSettings? = null
        setContent {
            OzeroDesktopTheme {
                Column(Modifier.size(900.dp, 600.dp).verticalScroll(rememberScrollState())) {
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
        onNodeWithTag("byedpi_save_btn").assertIsNotEnabled()
        onNodeWithTag("byedpi_reset_btn").assertIsNotEnabled()
        blacklistOption.performClick()
        onNodeWithTag("byedpi_reset_btn").performClick()
        disabledOption.assertIsSelected()
        assertEquals(null, saved)
        onNodeWithTag("byedpi_save_btn").assertIsNotEnabled()
        blacklistOption.performClick().assertIsSelected()
        disabledOption.assertIsNotSelected()

        onNode(hasText("Сохранить параметры")).performClick()
        assertEquals(DesktopByeDpiHostsMode.BLACKLIST, saved?.hostsMode)
    }
}
