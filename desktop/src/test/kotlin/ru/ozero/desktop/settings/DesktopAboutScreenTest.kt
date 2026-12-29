package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.net.URI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import ru.ozero.desktop.OZERO_RELEASES_URL
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopAboutScreenTest {
    @ParameterizedTest
    @CsvSource("360, 640, ru", "720, 405, en")
    fun `back control is accessible and invokes navigation`(width: Int, height: Int, language: String) =
        runComposeUiTest {
            var backs = 0
            setContent {
                Box(Modifier.size(width.dp, height.dp)) {
                    OzeroDesktopTheme(languageTag = language) {
                        DesktopAboutScreen(onBack = { backs++ })
                    }
                }
            }
            onNodeWithContentDescription(DesktopStrings.get("settings_back", language))
                .assertIsDisplayed().assertIsEnabled().performClick()
            runOnIdle { assertEquals(1, backs) }
        }

    @Test
    fun `small windows scroll from static version to channel`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(320.dp, 140.dp)) {
                OzeroDesktopTheme { DesktopAboutScreen(appVersionName = "1.2.3") }
            }
        }

        onNodeWithText("Версия 1.2.3").assertIsDisplayed().assertHasNoClickAction()
        onNodeWithText("Telegram-канал Ozero").performScrollTo().assertIsDisplayed()
        onNodeWithText("Система:", substring = true).assertDoesNotExist()
        onNodeWithText("Java runtime:", substring = true).assertDoesNotExist()
        onNodeWithText(OZERO_RELEASES_URL).assertDoesNotExist()
        onNodeWithText("Открыть страницу проекта").assertDoesNotExist()
        onNodeWithText("Версии и обновления").assertDoesNotExist()
    }

    @Test
    fun `icon and text retry the official channel without adding browser diagnostics`() = runComposeUiTest {
        val attempts = mutableListOf<URI>()
        var language by mutableStateOf("ru")
        setContent {
            OzeroDesktopTheme(languageTag = language) {
                DesktopAboutScreen(
                    openLink = {
                        attempts.add(it)
                        if (attempts.size == 1) throw UnsupportedOperationException()
                    },
                )
            }
        }
        val links = onAllNodes(hasAnyAncestor(hasTestTag("about_telegram")) and hasClickAction())
        links.assertCountEquals(2)
        links[0].assertIsEnabled().performClick()
        onNodeWithText("Не удалось открыть Telegram. Попробуйте ещё раз.").assertDoesNotExist()
        onNodeWithText("Система не позволяет открывать ссылки из Ozero.").assertDoesNotExist()
        runOnIdle { language = "en" }
        onNodeWithText("Could not open Telegram. Try again.").assertDoesNotExist()
        onNodeWithText(DesktopStrings.get("about_telegram_channel", "en")).assertIsEnabled().performClick()
        runOnIdle { assertEquals(List(2) { URI("https://t.me/vpn_ozero") }, attempts) }
    }
}
