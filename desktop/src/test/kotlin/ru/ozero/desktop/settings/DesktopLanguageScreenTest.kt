package ru.ozero.desktop.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopLanguageScreenTest {
    @Test
    fun `lists Android languages in order and applies the selection to the UI language`() = runComposeUiTest {
        val selections = mutableStateListOf<String?>()
        var stored by mutableStateOf<String?>(null)
        setContent {
            OzeroDesktopTheme(languageTag = DesktopStrings.resolveTag(stored ?: "ru")) {
                DesktopLanguageScreen(
                    currentTag = stored,
                    onSelect = { tag ->
                        selections += tag
                        stored = tag
                    },
                    saveError = if (stored == "ja") "Не удалось сохранить язык интерфейса." else null,
                )
            }
        }

        onNodeWithTag(DesktopLanguageScreenTestTags.SCREEN).assertIsDisplayed()
        onNodeWithTag(DesktopLanguageScreenTestTags.rowTag(null)).assertIsSelected()
        onNodeWithText("Системный").assertIsDisplayed()
        val order = DesktopStrings.SUPPORTED_TAGS.map { it.ifEmpty { null } }
        val tops = order.map { tag ->
            onNodeWithTag(DesktopLanguageScreenTestTags.rowTag(tag)).fetchSemanticsNode().positionInRoot.y
        }
        assertEquals(tops.sorted(), tops)

        onNodeWithText("English").performClick()
        onNodeWithTag(DesktopLanguageScreenTestTags.rowTag("en")).assertIsSelected()
        onNodeWithTag(DesktopLanguageScreenTestTags.rowTag(null)).assertIsNotSelected()
        // The system row label is translated once English is active.
        onNodeWithText("System").assertIsDisplayed()
        onNodeWithText("Deutsch").performScrollTo().performClick()
        onNodeWithText("Sprache", substring = true).assertDoesNotExist()
        onNodeWithTag(DesktopLanguageScreenTestTags.rowTag("de")).assertIsSelected()
        onNodeWithText("日本語").performScrollTo().performClick()
        onNodeWithText("Не удалось сохранить язык интерфейса.").assertIsDisplayed()

        runOnIdle { assertEquals(listOf("en", "de", "ja"), selections) }
    }

    @Test
    fun `composition language defaults to Russian and follows the provided tag`() = runComposeUiTest {
        var tag by mutableStateOf("ru")
        setContent {
            OzeroDesktopTheme {
                CompositionLocalProvider(LocalDesktopLanguageTag provides tag) {
                    androidx.compose.material3.Text(desktopString("settings_section_network"))
                }
            }
        }
        onNodeWithText("Сеть").assertIsDisplayed()
        tag = "en"
        onNodeWithText("Network").assertIsDisplayed()
    }
}
