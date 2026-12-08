package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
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
    fun `clean Linux setup links to the required Sing-box profile without starting ByeDPI`() = runComposeUiTest {
        val actions = mutableListOf<String>()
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
                    onConnect = { actions += "connect" },
                    onDisconnect = {},
                    onOpenRequiredProfile = { actions += "profiles" },
                )
            }
        }

        onNodeWithText("Подключить ByeDPI").assertIsNotEnabled()
        onNodeWithText("Открыть настройки Sing-box").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("profiles"), actions)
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
        onNodeWithText("Параметры ByeDPI").assertIsDisplayed()
        onNodeWithText("Подключить ByeDPI").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, connectCalls.get())
    }
}
