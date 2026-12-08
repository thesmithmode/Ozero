package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.masque.MasqueTransport

@OptIn(ExperimentalTestApi::class)
class DesktopMasqueSettingsScreenTest {
    @Test
    fun `registration asks for Cloudflare terms and cancel does not register`() = runComposeUiTest {
        val registrations = mutableListOf<Unit>()
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopMasqueSettingsScreen(
                        registered = false,
                        transport = MasqueTransport.AUTO,
                        autoEnabled = false,
                        canClear = true,
                        active = false,
                        busy = false,
                        error = null,
                        onRegister = { registrations.add(Unit) },
                        onClear = {},
                        onTransport = {},
                        onAutoEnabled = {},
                    )
                }
            }
        }

        onNodeWithText("Зарегистрировать WARP").assertIsDisplayed().performClick()
        onNodeWithText("Для создания отдельного профиля WARP необходимо принять условия Cloudflare.")
            .assertIsDisplayed()
        onNodeWithText("Удалить профиль").assertIsDisplayed()
        onNodeWithText("Отмена").performClick()

        onNodeWithText("Регистрация MASQUE").assertDoesNotExist()
        assertEquals(emptyList<Unit>(), registrations)
    }

    @Test
    fun `accepting Cloudflare terms invokes registration once`() = runComposeUiTest {
        val registrations = mutableListOf<Unit>()
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopMasqueSettingsScreen(
                        registered = false,
                        transport = MasqueTransport.AUTO,
                        autoEnabled = false,
                        canClear = false,
                        active = false,
                        busy = false,
                        error = null,
                        onRegister = { registrations.add(Unit) },
                        onClear = {},
                        onTransport = {},
                        onAutoEnabled = {},
                    )
                }
            }
        }

        onNodeWithText("Зарегистрировать WARP").performClick()
        onNodeWithText("Принять и зарегистрировать").assertIsDisplayed().performClick()

        onNodeWithText("Регистрация MASQUE").assertDoesNotExist()
        assertEquals(listOf(Unit), registrations)
    }
}
