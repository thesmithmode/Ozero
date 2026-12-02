package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopByeDpiSettingsScreenUiTest {
    @Test
    fun `ByeDPI settings screen lays out editor inside its scrolling container`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.fillMaxSize()) {
                    ByeDpiDesktopSettingsScreen(
                        modifier = Modifier.fillMaxSize(),
                        available = true,
                        unavailableReason = "",
                        anotherSessionActive = false,
                        state = DesktopVpnController.State.STOPPED,
                        failure = null,
                        operationPending = false,
                        settings = DesktopByeDpiSettings(),
                        settingsError = null,
                        settingsEditable = true,
                        onSaveSettings = {},
                        onConnect = {},
                        onDisconnect = {},
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithText("Параметры ByeDPI").assertIsDisplayed()
        onNodeWithText("Подключить ByeDPI").assertIsDisplayed()
    }
}
