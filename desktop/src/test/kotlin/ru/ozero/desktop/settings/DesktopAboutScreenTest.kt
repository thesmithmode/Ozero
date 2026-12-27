package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.net.URI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OZERO_RELEASES_URL
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopAboutScreenTest {
    @Test
    fun `small windows scroll from version and channel to neutral build details`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(320.dp, 140.dp)) {
                OzeroDesktopTheme { DesktopAboutScreen(appVersionName = "1.2.3") }
            }
        }

        onNodeWithText("Версия 1.2.3").assertIsDisplayed()
        onNodeWithText("Telegram-канал Ozero").performScrollTo().assertIsDisplayed()
        onNodeWithTag("about_version").performScrollTo().performClick()
        onNodeWithText("Java runtime:", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `Android about channel link is shown and opens the official channel`() = runComposeUiTest {
        val openedLinks = mutableListOf<URI>()
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopAboutScreen(
                        canOpenLinks = true,
                        openLink = {
                            openedLinks.add(it)
                        },
                    )
                }
            }
        }

        onNodeWithText("Telegram-канал Ozero")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()

        assertEquals(listOf(URI("https://t.me/vpn_ozero")), openedLinks)
    }

    @Test
    fun `expanded desktop about exposes only the official Telegram group`() = runComposeUiTest {
        val openedLinks = mutableListOf<URI>()
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopAboutScreen(canOpenLinks = true, openLink = openedLinks::add)
                }
            }
        }

        onNodeWithTag("about_version").performClick()
        onNodeWithText("Открыть страницу проекта").assertDoesNotExist()
        onNodeWithText("Версии и обновления").assertDoesNotExist()
        onNodeWithText("Система:", substring = true).assertExists()
        onNodeWithText("Java runtime:", substring = true).assertExists()
        onNodeWithText("Telegram-канал Ozero").assertIsEnabled().performClick()
        assertEquals(listOf(URI("https://t.me/vpn_ozero")), openedLinks)
    }

    @Test
    fun `about screen shows the desktop app version`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopAboutScreen(appVersionName = "1.2.3")
                }
            }
        }

        onNodeWithText("Версия 1.2.3").assertExists()
        onNodeWithText("Открыть страницу проекта").assertDoesNotExist()
        onNodeWithText("Версии и обновления").assertDoesNotExist()
        onNodeWithTag("about_version").performClick()
        onNodeWithText("Java runtime:", substring = true).assertIsDisplayed()
        onNodeWithText("Открыть страницу проекта").assertDoesNotExist()
        onNodeWithText("Версии и обновления").assertDoesNotExist()
        onNodeWithTag("about_version").performClick()
        onNodeWithText("Java runtime:", substring = true).assertDoesNotExist()
    }

    @Test
    fun `external link controls explain when desktop cannot open links`() = runComposeUiTest {
        val openedLinks = mutableListOf<URI>()
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopAboutScreen(
                        canOpenLinks = false,
                        openLink = {
                            openedLinks.add(it)
                        },
                    )
                }
            }
        }

        onNodeWithText("Telegram-канал Ozero").assertIsNotEnabled().performClick()
        onNodeWithText("Система не позволяет открывать ссылки из Ozero.").assertExists()

        assertEquals(emptyList<URI>(), openedLinks)
    }

    @Test
    fun `expanded neutral build details stay readable without a browser`() = runComposeUiTest {
        val openedLinks = mutableListOf<URI>()
        setContent {
            Box(Modifier.size(460.dp, 900.dp)) {
                OzeroDesktopTheme {
                    DesktopAboutScreen(canOpenLinks = false, openLink = openedLinks::add, appVersionName = "test")
                }
            }
        }

        onNodeWithTag("about_version").performClick()
        onNodeWithText("Открыть страницу проекта").assertDoesNotExist()
        onNodeWithText("Версии и обновления").assertDoesNotExist()
        onNodeWithText("Telegram-канал Ozero").assertIsNotEnabled()
        onNodeWithText("Система:", substring = true).assertExists()
        onNodeWithText("Java runtime:", substring = true).assertExists()
        onNodeWithTag("about_version").performClick()
        onNodeWithText("Открыть страницу проекта").assertDoesNotExist()
        assertTrue(openedLinks.isEmpty())
    }

    @Test
    fun `release link opens and reports browser failure until retry`() = runComposeUiTest {
        val attempts = mutableListOf<URI>()
        setContent {
            OzeroDesktopTheme {
                DesktopAboutScreen(canOpenLinks = true, openLink = { uri ->
                    attempts.add(uri)
                    if (attempts.size == 1) error("unavailable")
                })
            }
        }
        onNodeWithTag("about_version").performClick()
        onNodeWithText("Desktop-клиент для Windows и Linux.").assertDoesNotExist()
        onNodeWithText(OZERO_RELEASES_URL).performClick()
        onAllNodesWithText(OZERO_RELEASES_URL).assertCountEquals(2)
        onNode(hasText(OZERO_RELEASES_URL) and hasClickAction()).assertIsEnabled().performClick()
        onAllNodesWithText(OZERO_RELEASES_URL).assertCountEquals(1)
        assertEquals(List(2) { URI(OZERO_RELEASES_URL) }, attempts)
    }

    @Test
    fun `about page reports link failure and clears it after a successful retry`() = runComposeUiTest {
        val attemptedLinks = mutableListOf<URI>()
        var language by mutableStateOf("ru")
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    CompositionLocalProvider(LocalDesktopLanguageTag provides language) {
                        DesktopAboutScreen(
                            canOpenLinks = true,
                            openLink = { uri ->
                                attemptedLinks.add(uri)
                                if (attemptedLinks.size == 1) {
                                    throw UnsupportedOperationException("fake link opener is unavailable")
                                }
                            },
                        )
                    }
                }
            }
        }

        onNodeWithTag("about_version").performClick()
        onNodeWithText("Открыть страницу проекта").assertDoesNotExist()
        onNodeWithText("Версии и обновления").assertDoesNotExist()
        onNodeWithText("Telegram-канал Ozero")
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)

        onNodeWithText("Не удалось открыть Telegram. Попробуйте ещё раз.").assertExists()
        runOnIdle {
            assertEquals(listOf(URI("https://t.me/vpn_ozero")), attemptedLinks)
            language = "en"
        }
        onNodeWithText("Could not open Telegram. Try again.").assertExists()
        onNodeWithText(DesktopStrings.get("about_telegram_channel", "en")).assertIsEnabled().performClick()
        onNodeWithText("Could not open Telegram. Try again.").assertDoesNotExist()
        runOnIdle {
            assertEquals(List(2) { URI("https://t.me/vpn_ozero") }, attemptedLinks)
        }
        onNodeWithText("Новые версии нужно проверять и устанавливать вручную.", substring = true).assertDoesNotExist()
    }
}
