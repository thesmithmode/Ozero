package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopByeDpiSettingsScreenUiTest {
    @Test
    fun `unavailable ByeDPI explains the limitation and blocks connect`() = runComposeUiTest {
        val connectCalls = AtomicInteger()
        val reason = "ByeDPI full-tunnel use is unavailable on Windows"
        setContent {
            OzeroDesktopTheme {
                ByeDpiDesktopSettingsScreen(
                    available = false,
                    unavailableReason = reason,
                    state = DesktopVpnController.State.STOPPED,
                    failure = null,
                    operationPending = false,
                    settings = DesktopByeDpiSettings(),
                    settingsError = null,
                    settingsEditable = false,
                    onSaveSettings = {},
                    onConnect = { connectCalls.incrementAndGet() },
                    onDisconnect = {},
                )
            }
        }

        onNodeWithText(reason).assertIsDisplayed()
        onNodeWithText("Отключено").performScrollTo().assertIsDisplayed()
        onNodeWithText("Подключить ByeDPI").assertIsNotEnabled()
        assertEquals(0, connectCalls.get())
    }

    @Test
    fun `clean Linux setup can start standalone ByeDPI`() = runComposeUiTest {
        val actions = AtomicInteger()
        setContent {
            OzeroDesktopTheme {
                ByeDpiDesktopSettingsScreen(
                    available = true,
                    unavailableReason = "",
                    state = DesktopVpnController.State.STOPPED,
                    failure = null,
                    operationPending = false,
                    settings = DesktopByeDpiSettings(),
                    settingsError = null,
                    settingsEditable = true,
                    onSaveSettings = {},
                    onConnect = { actions.incrementAndGet() },
                    onDisconnect = {},
                )
            }
        }

        onNodeWithText("Подключить ByeDPI").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, actions.get())
    }

    @Test
    fun `unverified active ByeDPI does not display a continuing check`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                ByeDpiDesktopSettingsScreen(
                    available = true,
                    unavailableReason = "",
                    state = DesktopVpnController.State.ACTIVE_UNVERIFIED,
                    failure = null,
                    operationPending = false,
                    settings = DesktopByeDpiSettings(),
                    settingsError = null,
                    settingsEditable = false,
                    onSaveSettings = {},
                    onConnect = {},
                    onDisconnect = {},
                    connectionUnconfirmed = true,
                )
            }
        }
        onNodeWithText("Доступ в интернет не подтверждён").performScrollTo().assertIsDisplayed()
        onNodeWithText("Проверка подключения…").assertDoesNotExist()
    }

    @Test
    fun `ByeDPI controls remain reachable in a constrained viewport and dispatch connect`() = runComposeUiTest {
        val connectCalls = AtomicInteger()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.height(300.dp)) {
                    ByeDpiDesktopSettingsScreen(
                        modifier = Modifier.fillMaxSize(),
                        available = true,
                        unavailableReason = "",
                        state = DesktopVpnController.State.STOPPED,
                        failure = null,
                        operationPending = false,
                        settings = DesktopByeDpiSettings(),
                        settingsError = null,
                        settingsEditable = true,
                        onSaveSettings = {},
                        onConnect = { connectCalls.incrementAndGet() },
                        onDisconnect = {},
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithText("Подключить ByeDPI").assertIsNotDisplayed()
        onNodeWithText("Режим настройки").performScrollTo().assertIsDisplayed()
        onNodeWithText("Подключить ByeDPI").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, connectCalls.get())
    }
}
