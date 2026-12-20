package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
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
    fun `active registered profile keeps error visible and disables profile controls`() = runComposeUiTest {
        setContent {
            Box(Modifier.size(460.dp, 900.dp)) {
                OzeroDesktopTheme {
                    DesktopMasqueSettingsScreen(
                        registered = true,
                        transport = MasqueTransport.H3,
                        autoEnabled = true,
                        canClear = true,
                        active = true,
                        busy = false,
                        error = "Туннель завершился с ошибкой",
                        onRegister = {},
                        onClear = {},
                        onTransport = {},
                        onAutoEnabled = {},
                    )
                }
            }
        }

        onNodeWithText("Профиль зарегистрирован").assertIsDisplayed()
        onNodeWithText("Туннель завершился с ошибкой").assertIsDisplayed()
        onNodeWithText("Зарегистрировать WARP").assertIsNotEnabled()
        onNodeWithText("Удалить профиль").assertIsNotEnabled()
        onNodeWithText("Авто").assertIsNotEnabled()
        onNodeWithText("HTTP/2").assertIsNotEnabled()
        onNodeWithText("HTTP/3").assertIsNotEnabled()
        onNode(isToggleable()).assertIsNotEnabled()
    }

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
            .assertExists()
        onNodeWithText("Удалить профиль").assertExists()
        onNodeWithText("Отмена").performClick()

        onNodeWithText("Условия Cloudflare").assertDoesNotExist()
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

        onNodeWithText("Условия Cloudflare").assertDoesNotExist()
        assertEquals(listOf(Unit), registrations)
    }

    @Test
    fun `clear confirmation invokes removal and transport selection reports its choice`() = runComposeUiTest {
        val transports = mutableListOf<MasqueTransport>()
        var clearCalls = 0
        var autoEnabled: Boolean? = null
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopMasqueSettingsScreen(
                        registered = true,
                        transport = MasqueTransport.AUTO,
                        autoEnabled = false,
                        canClear = true,
                        active = false,
                        busy = false,
                        error = null,
                        onRegister = {},
                        onClear = { clearCalls++ },
                        onTransport = transports::add,
                        onAutoEnabled = { autoEnabled = it },
                    )
                }
            }
        }

        onNodeWithText("HTTP/2").performClick()
        onNode(isToggleable()).performClick()
        onNodeWithText("Удалить профиль").performClick()
        onNodeWithText("Для следующего подключения потребуется новая регистрация.").assertIsDisplayed()
        onNodeWithTag("masque_confirm_clear").performClick()

        assertEquals(listOf(MasqueTransport.H2), transports)
        assertEquals(true, autoEnabled)
        assertEquals(1, clearCalls)
    }

    @Test
    fun `busy registration disables profile and transport actions`() = runComposeUiTest {
        var registrations = 0
        var clears = 0
        var transportChanges = 0
        setContent {
            Box(Modifier.size(460.dp, 700.dp)) {
                OzeroDesktopTheme {
                    DesktopMasqueSettingsScreen(
                        registered = false,
                        transport = MasqueTransport.AUTO,
                        autoEnabled = false,
                        canClear = true,
                        active = false,
                        busy = true,
                        error = "Регистрация ещё выполняется",
                        onRegister = { registrations++ },
                        onClear = { clears++ },
                        onTransport = { transportChanges++ },
                        onAutoEnabled = {},
                    )
                }
            }
        }

        onNodeWithText("Регистрация ещё выполняется").assertIsDisplayed()
        onNodeWithText("Выполняется операция…").assertExists()
        onNodeWithText("Зарегистрировать WARP").assertIsNotEnabled()
        onNodeWithText("Удалить профиль").assertIsNotEnabled()
        onNodeWithText("HTTP/2").assertIsNotEnabled()
        onNode(isToggleable()).assertIsNotEnabled()
        assertEquals(0, registrations + clears + transportChanges)
    }
}
