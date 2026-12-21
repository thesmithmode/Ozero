package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

@OptIn(ExperimentalTestApi::class)
class DesktopHomeProxyPanelBranchMatrixTest {
    @Test
    fun `proxy endpoint card follows endpoint presence in wide and compact home layouts`() = runComposeUiTest {
        var endpoint by mutableStateOf<SocksEndpoint?>(null)
        var width by mutableStateOf(460.dp)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(width, 800.dp)) {
                    HomePage(model = model(endpoint), actions = actions())
                }
            }
        }

        onNodeWithText("Локальный SOCKS5 запущен").assertDoesNotExist()
        endpoint = SocksEndpoint("127.0.0.1", 1080)
        waitForIdle()
        onNodeWithText("Локальный SOCKS5 запущен").assertExists()
        onNodeWithText("Тип: SOCKS5").assertExists()
        onNodeWithText("Хост: 127.0.0.1").assertExists()
        onNodeWithText("Порт: 1080").assertExists()
        onNodeWithText("Копировать адрес").assertExists()

        width = 340.dp
        waitForIdle()
        onNodeWithText("Тип: SOCKS5").assertExists()
        onNodeWithText("Хост: 127.0.0.1").assertExists()
        onNodeWithText("Порт: 1080").assertExists()
        onNodeWithText("Копировать адрес").assertExists()

        width = 360.dp
        endpoint = SocksEndpoint("::1", 2080)
        waitForIdle()
        onNodeWithText("Хост: ::1").assertExists()
        onNodeWithText("Порт: 2080").assertExists()
        onNodeWithText("Копировать адрес").assertExists()

        endpoint = null
        waitForIdle()
        onNodeWithText("Локальный SOCKS5 запущен").assertDoesNotExist()
    }

    private fun model(endpoint: SocksEndpoint?) = DesktopHomePageModel(
        profileError = null,
        session = DesktopHomePageSession(
            connection = DesktopHomePageConnection(
                snapshot = SingboxDesktopConnection.Snapshot(
                    state = DesktopVpnController.State.STOPPED,
                    operationPending = false,
                    disconnecting = false,
                    errorMessage = null,
                ),
                activeProxyEndpoint = endpoint,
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
                active = false,
                label = null,
                state = DesktopVpnController.State.STOPPED,
                operationPending = false,
            ),
            liveTraffic = DesktopLiveTraffic.EMPTY,
        ),
        controls = DesktopHomePageControls(
            manualEngineId = null,
            engineAutoPriority = emptyList(),
            selectedEngineAvailable = true,
            selectedEngineSupported = false,
        ),
        autoConnectAtLaunch = false,
        showCancelConnect = false,
    )

    private fun actions() = DesktopHomePageActions(
        onAutoConnectHandled = {},
        onAutoConnectUnavailable = {},
        onManualEngineSelect = { true },
        onCancelConnect = {},
        onConnect = {},
        onDisconnect = {},
        onDisconnectOther = {},
        onOpenManualEngineSettings = {},
    )
}
