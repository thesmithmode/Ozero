package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopHomeScreenStateMatrixTest {
    @Test
    fun `other engine status matrix prioritizes stopping and pending operation states`() = runComposeUiTest {
        var otherState by mutableStateOf(DesktopVpnController.State.STOPPED)
        var otherPending by mutableStateOf(false)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 900.dp)) {
                    HomePage(
                        model = model(
                            otherSessionActive = true,
                            otherSessionLabel = "FPTN",
                            otherSessionState = otherState,
                            otherSessionOperationPending = otherPending,
                        ),
                        actions = actions(),
                    )
                }
            }
        }

        val cases = listOf(
            Triple(DesktopVpnController.State.STOPPED, false, "Подключение…"),
            Triple(DesktopVpnController.State.STARTING, false, "Подключение…"),
            Triple(DesktopVpnController.State.STARTING, true, "Подключение…"),
            Triple(DesktopVpnController.State.ACTIVE_UNVERIFIED, false, "Проверка подключения…"),
            Triple(DesktopVpnController.State.VERIFIED, false, "Подключено"),
            Triple(DesktopVpnController.State.STOPPING, true, "Отключение…"),
            Triple(DesktopVpnController.State.FAILED, false, "Ошибка"),
        )

        cases.forEach { (state, pending, expectedStatus) ->
            runOnIdle {
                otherState = state
                otherPending = pending
            }
            waitForIdle()
            onNodeWithText(expectedStatus).assertIsDisplayed()
        }
    }

    @Test
    fun `switching shows the transition and previous engine`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 900.dp)) {
                    HomePage(
                        model = model(switching = true),
                        actions = actions(),
                    )
                }
            }
        }
        onNodeWithText("Переключение…").assertIsDisplayed()
        onNodeWithTag(HOME_STATUS_SUBTITLE_TEST_TAG).assertTextEquals("WARP")
    }

    private fun model(
        otherSessionActive: Boolean = false,
        otherSessionLabel: String? = null,
        otherSessionState: DesktopVpnController.State = DesktopVpnController.State.STOPPED,
        otherSessionOperationPending: Boolean = false,
        switching: Boolean = false,
    ) = DesktopHomePageModel(
        profileError = null,
        session = DesktopHomePageSession(
            connection = DesktopHomePageConnection(
                snapshot = SingboxDesktopConnection.Snapshot(
                    state = DesktopVpnController.State.STOPPED,
                    operationPending = false,
                    disconnecting = false,
                    errorMessage = null,
                ),
                activeProxyEndpoint = null,
                ipMetadata = null,
            ),
            warpSnapshot = DesktopWarpConnection.Snapshot(
                state = DesktopWarpConnection.State.STOPPED,
                operationPending = false,
                errorMessage = null,
                activeProfileName = null,
                peerHandshakeConfirmed = false,
                receivedBytes = null,
                sentBytes = null,
            ),
            otherSession = DesktopHomeOtherSession(
                active = otherSessionActive,
                label = otherSessionLabel,
                state = otherSessionState,
                operationPending = otherSessionOperationPending,
            ),
            liveTraffic = DesktopLiveTraffic.EMPTY,
            switching = switching,
            switchingFrom = "WARP".takeIf { switching },
        ),
        controls = DesktopHomePageControls(
            manualEngineId = null,
            engineAutoPriority = emptyList(),
            supportedEngineIds = emptySet(),
            selectedEngineAvailable = true,
            selectedEngineSupported = false,
        ),
        autoConnectAtLaunch = false,
        showCancelConnect = false,
    )

    private fun actions(onConnect: () -> Unit = {}) = DesktopHomePageActions(
        onAutoConnectHandled = {},
        onAutoConnectUnavailable = {},
        onManualEngineSelect = { true },
        onCancelConnect = {},
        onConnect = onConnect,
        onDisconnect = {},
        onDisconnectOther = {},
        onOpenManualEngineSettings = {},
    )
}
