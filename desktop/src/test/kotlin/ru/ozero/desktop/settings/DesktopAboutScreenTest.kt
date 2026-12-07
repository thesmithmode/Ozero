package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.net.URI
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopAboutScreenTest {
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

        onNodeWithText("Канал Ozero в Telegram")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()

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

        onNodeWithText("Версия 1.2.3").assertIsDisplayed()
    }

    @Test
    fun `external link controls are disabled when desktop has no browser handler`() = runComposeUiTest {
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

        onNodeWithText("Канал Ozero в Telegram").assertIsNotEnabled().performClick()

        assertEquals(emptyList<URI>(), openedLinks)
    }
}
