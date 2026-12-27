package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class ByeDpiDesktopSettingsScreenMatrixTest {
    @Test
    fun `settings never add connection controls or status for any session state`() = runComposeUiTest {
        var state by mutableStateOf(DesktopVpnController.State.STOPPED)
        setContent {
            OzeroDesktopTheme {
                ByeDpiDesktopSettingsScreen(
                    availability = ByeDpiScreenAvailability(true, ""),
                    state = state,
                    failure = "Tunnel failure",
                    operationPending = false,
                    settings = DesktopByeDpiSettings(),
                    settingsError = null,
                    settingsEditable = true,
                    onSaveSettings = {},
                    onConnect = { error("Settings must not connect") },
                    onDisconnect = { error("Settings must not disconnect") },
                )
            }
        }
        DesktopVpnController.State.entries.forEach { next ->
            runOnIdle { state = next }
            onNodeWithText("Режим настройки").assertIsDisplayed()
            onNodeWithText("Подключить ByeDPI").assertDoesNotExist()
            onNodeWithText("Отключить ByeDPI").assertDoesNotExist()
            onNodeWithText("Tunnel failure").assertDoesNotExist()
        }
    }

    @Test
    fun `unavailable settings retain the Android layout and failed save can be retried when editable`() {
        runComposeUiTest {
            var editable by mutableStateOf(false)
            val saved = mutableListOf<DesktopByeDpiSettings>()
            val settings = DesktopByeDpiSettings()
            setContent {
                OzeroDesktopTheme {
                    Box(Modifier.size(700.dp, 900.dp)) {
                        ByeDpiDesktopSettingsScreen(
                            availability = ByeDpiScreenAvailability(false, "ByeDPI cannot use the system tunnel"),
                            state = DesktopVpnController.State.VERIFIED,
                            failure = null,
                            operationPending = false,
                            settings = settings,
                            settingsError = "Не удалось сохранить параметры.",
                            settingsEditable = editable,
                            onSaveSettings = { saved += it },
                            onConnect = {},
                            onDisconnect = {},
                        )
                    }
                }
            }
            onNodeWithText("ByeDPI cannot use the system tunnel").assertDoesNotExist()
            onNodeWithText("Не удалось сохранить параметры.")
                .performScrollTo().assertIsDisplayed()
            onNodeWithText("Сохранить").performScrollTo().assertIsNotEnabled()
            runOnIdle { editable = true }
            onNodeWithText("Сохранить")
                .assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            assertEquals(listOf(settings), saved)
        }
    }
}
