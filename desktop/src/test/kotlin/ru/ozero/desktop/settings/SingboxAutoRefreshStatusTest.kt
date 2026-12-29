package ru.ozero.desktop.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class SingboxAutoRefreshStatusTest {
    @Test
    fun `auto refresh status closes with persistent diagnostics`() = runComposeUiTest {
        var advanced by mutableStateOf(true)
        setContent {
            OzeroDesktopTheme {
                SingboxProfileSettingsScreen(
                    advanced = advanced,
                    navigation = SingboxNavigationActions(onAdvancedBack = { advanced = false }),
                    importInputs = SingboxImportInputs(
                        profile = null, profileId = null, savedProfileId = null, importError = null,
                        preferencesError = "Preferences diagnostic",
                    ),
                    connectionSnapshot = SingboxDesktopConnection.Snapshot(
                        state = DesktopVpnController.State.STOPPED, operationPending = false,
                        disconnecting = false, errorMessage = null,
                    ),
                    subscriptionState = SingboxSubscriptionState(
                        refreshingSubscriptionId = AUTO_SUBSCRIPTIONS_REFRESH_ID,
                        subscriptionError = "Global subscription diagnostic",
                    ),
                    onImport = { false },
                    onSaveSelection = {},
                )
            }
        }
        onNodeWithTag("singbox_advanced_more_button").performClick()
        onNodeWithText("Состояние").performClick()
        onNodeWithText("Выполняется автообновление подписок…").assertExists()
        onNodeWithText("Global subscription diagnostic").assertExists()
        mainClock.autoAdvance = false
        onNodeWithText("Отмена").performClick()
        waitUntil(timeoutMillis = 5_000) {
            mainClock.advanceTimeByFrame()
            onAllNodesWithText("Отмена").fetchSemanticsNodes().isEmpty()
        }
        onNodeWithTag("singbox_advanced_back").performClick()
        waitUntil(timeoutMillis = 5_000) {
            mainClock.advanceTimeByFrame()
            onAllNodesWithText("Preferences diagnostic").fetchSemanticsNodes().isNotEmpty() ||
                onAllNodesWithText("Global subscription diagnostic").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("singbox_advanced_settings_button").assertExists()
    }

}
