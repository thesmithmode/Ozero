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
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.LanguageScreenTestTags
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopLanguageScreenTest {
    @Test
    fun failedSaveKeepsTheStoredSelectionUntilRetrySucceeds() = runComposeUiTest {
        var stored by mutableStateOf<String?>("ru")
        var error by mutableStateOf<String?>(null)
        val failure = "Не удалось сохранить язык интерфейса."
        val selections = mutableListOf<String?>()
        var backs = 0
        setContent {
            OzeroDesktopTheme {
                DesktopLanguageScreen(
                    currentTag = stored,
                    onBack = { backs++ },
                    onSelect = { tag ->
                        selections += tag
                        if (selections.size == 1) {
                            error = failure
                        } else {
                            stored = tag
                            error = null
                        }
                    },
                    saveError = error,
                )
            }
        }
        val system = onNodeWithTag(LanguageScreenTestTags.rowTag(null))
        val russian = onNodeWithTag(LanguageScreenTestTags.rowTag("ru"))
        system.performClick()
        onNodeWithText(failure).assertIsDisplayed()
        russian.assertIsSelected()
        system.assertIsNotSelected().performClick()
        onNodeWithText(failure).assertDoesNotExist()
        system.assertIsSelected()
        russian.assertIsNotSelected()
        onNodeWithTag(LanguageScreenTestTags.BACK).performClick()
        runOnIdle {
            assertEquals(listOf<String?>(null, null), selections)
            assertEquals(1, backs)
        }
    }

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

        onNodeWithTag(LanguageScreenTestTags.SCREEN).assertIsDisplayed()
        onNodeWithTag(LanguageScreenTestTags.rowTag(null)).assertIsSelected()
        onNodeWithText("Системный").assertIsDisplayed()
        val order = DesktopStrings.SUPPORTED_TAGS.map { it.ifEmpty { null } }
        order.forEachIndexed { index, tag ->
            onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag(LanguageScreenTestTags.SCREEN)))
                .performScrollToIndex(index)
            onNodeWithTag(LanguageScreenTestTags.rowTag(tag)).assertIsDisplayed()
        }
        onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag(LanguageScreenTestTags.SCREEN)))
            .performScrollToIndex(0)

        onNodeWithText("English").performClick()
        onNodeWithTag(LanguageScreenTestTags.rowTag("en")).assertIsSelected()
        onNodeWithTag(LanguageScreenTestTags.rowTag(null)).assertIsNotSelected()
        // The system row label is translated once English is active.
        onNodeWithText("System").assertIsDisplayed()
        onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag(LanguageScreenTestTags.SCREEN)))
            .performScrollToIndex(order.indexOf("de"))
        onNodeWithText("Deutsch").performClick()
        onNodeWithText("Sprache", substring = true).assertDoesNotExist()
        onNodeWithTag(LanguageScreenTestTags.rowTag("de")).assertIsSelected()
        onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag(LanguageScreenTestTags.SCREEN)))
            .performScrollToIndex(order.indexOf("ja"))
        onNodeWithText("日本語").performClick()
        onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag(LanguageScreenTestTags.SCREEN)))
            .performScrollToIndex(0)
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
