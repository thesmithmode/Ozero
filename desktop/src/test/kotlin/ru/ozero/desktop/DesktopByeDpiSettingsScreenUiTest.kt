package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopByeDpiSettingsScreenUiTest {
    @Test
    fun `strategies open in a constrained viewport without a separate availability message`() = runComposeUiTest {
        var opened = 0
        val reason = "ByeDPI full-tunnel use is unavailable on Windows"
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.height(300.dp)) {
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
                        onConnect = { error("Settings must not connect") },
                        onDisconnect = { error("Settings must not disconnect") },
                        onOpenStrategy = { opened++ },
                    )
                }
            }
        }
        onNodeWithText(reason).assertDoesNotExist()
        onNodeWithText("Подбор стратегий").performScrollTo().assertIsDisplayed().performClick()
        runOnIdle { assertEquals(1, opened) }
    }
}
