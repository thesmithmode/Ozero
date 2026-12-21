package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopPalette
import ru.ozero.desktop.OzeroDesktopTheme
import java.net.URI

@OptIn(ExperimentalTestApi::class)
class DesktopAboutScreenTest {
    @Test
    fun `small windows scroll from version and channel to update controls`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(320.dp, 140.dp)) {
                OzeroDesktopTheme { DesktopAboutScreen(appVersionName = "1.2.3") }
            }
        }

        onNodeWithText("Версия 1.2.3").assertIsDisplayed()
        onNodeWithText("Telegram-канал Ozero").assertIsDisplayed()
        onNodeWithTag("about_version").performClick()
        onNodeWithText("Версии и обновления").performScrollTo().assertIsDisplayed()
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
    fun `about project link opens the official project page`() = runComposeUiTest {
        val openedLinks = mutableListOf<URI>()
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopAboutScreen(canOpenLinks = true, openLink = openedLinks::add)
                }
            }
        }

        onNodeWithTag("about_version").performClick()
        onNodeWithText("Открыть страницу проекта")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()

        assertEquals(listOf(URI("https://github.com/thesmithmode/Ozero")), openedLinks)
    }

    @Test
    fun `versions and updates link opens the official releases page`() = runComposeUiTest {
        val openedLinks = mutableListOf<URI>()
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopAboutScreen(canOpenLinks = true, openLink = openedLinks::add)
                }
            }
        }

        onNodeWithTag("about_version").performClick()
        onNodeWithText("Версии и обновления")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()

        assertEquals(listOf(URI("https://github.com/thesmithmode/Ozero/releases")), openedLinks)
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
        onNodeWithText("Версии и обновления").assertIsDisplayed()
        onNodeWithTag("about_version").performClick()
        onNodeWithText("Версии и обновления").assertDoesNotExist()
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
    fun `expanded build details keep project links disabled without a browser`() = runComposeUiTest {
        val openedLinks = mutableListOf<URI>()
        setContent {
            Box(Modifier.size(460.dp, 900.dp)) {
                OzeroDesktopTheme {
                    DesktopAboutScreen(canOpenLinks = false, openLink = openedLinks::add, appVersionName = "test")
                }
            }
        }

        onNodeWithTag("about_version").performClick()
        listOf("Открыть страницу проекта", "Версии и обновления").forEach { label ->
            onNodeWithText(label).assertIsNotEnabled().performClick()
        }
        onNodeWithText("Система:", substring = true).assertExists()
        onNodeWithText("Java runtime:", substring = true).assertExists()
        onNodeWithTag("about_version").performClick()
        onNodeWithText("Открыть страницу проекта").assertDoesNotExist()
        assertTrue(openedLinks.isEmpty())
    }

    @Test
    fun `about page remains usable when the external link callback fails`() = runComposeUiTest {
        val attemptedLinks = mutableListOf<URI>()
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopAboutScreen(
                        canOpenLinks = true,
                        openLink = { uri ->
                            attemptedLinks.add(uri)
                            throw UnsupportedOperationException("fake link opener is unavailable")
                        },
                    )
                }
            }
        }

        onNodeWithTag("about_version").performClick()
        listOf(
            "Открыть страницу проекта",
            "Telegram-канал Ozero",
            "Версии и обновления",
        ).forEach { label ->
            onNodeWithText(label)
                .assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
        }

        runOnIdle {
            assertEquals(
                listOf(
                    URI("https://github.com/thesmithmode/Ozero"),
                    URI("https://t.me/vpn_ozero"),
                    URI("https://github.com/thesmithmode/Ozero/releases"),
                ),
                attemptedLinks,
            )
        }
        onNodeWithText("Новые версии нужно проверять и устанавливать вручную.", substring = true).assertExists()
    }

    @Test
    fun `about link button colors keep enabled and unavailable states legible in both themes`() {
        listOf(DesktopPalette.Dark, DesktopPalette.Light).forEach { palette ->
            val colors = desktopAboutLinkButtonColorPolicy(palette)

            assertTrue(contrastRatio(colors.contentColor, colors.containerColor) >= MINIMUM_TEXT_CONTRAST)
            assertTrue(
                contrastRatio(colors.disabledContentColor, colors.disabledContainerColor) >= MINIMUM_TEXT_CONTRAST,
            )
            assertTrue(
                contrastRatio(colors.disabledBorderColor, colors.disabledContainerColor) >= MINIMUM_NON_TEXT_CONTRAST,
            )
        }
    }

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val foregroundLuminance = relativeLuminance(foreground)
        val backgroundLuminance = relativeLuminance(background)
        val lighter = maxOf(foregroundLuminance, backgroundLuminance)
        val darker = minOf(foregroundLuminance, backgroundLuminance)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun relativeLuminance(color: Color): Double {
        val argb = color.toArgb()
        fun linearize(value: Int): Double {
            val channel = value / 255.0
            return if (channel <= 0.04045) channel / 12.92 else ((channel + 0.055) / 1.055).let { it * it * it }
        }
        return 0.2126 * linearize(argb shr 16 and 0xFF) +
            0.7152 * linearize(argb shr 8 and 0xFF) +
            0.0722 * linearize(argb and 0xFF)
    }

    private companion object {
        const val MINIMUM_TEXT_CONTRAST = 4.5
        const val MINIMUM_NON_TEXT_CONTRAST = 3.0
    }
}
